package dev.anvil.core.provider;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;
import dev.anvil.core.tool.ToolRegistry;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Adapter for the Google Gemini generateContent API.
 */
public final class GeminiProvider implements LlmProvider {

	private static final Gson GSON = new Gson();
	private static final Pattern VERSION = Pattern.compile("gemini-(\\d+)(?:\\.(\\d+))?");
	private final ProviderConfig config;
	private final HttpClient http;

	public GeminiProvider(ProviderConfig config) {
		this(config, ProviderHttpHelper.defaultClient());
	}

	GeminiProvider(ProviderConfig config, HttpClient http) {
		this.config = Objects.requireNonNull(config, "config must not be null");
		this.http = Objects.requireNonNull(http, "http must not be null");
	}

	@Override
	public String name() {
		return "gemini:" + config.model();
	}

	@Override
	public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) throws Exception {
		Objects.requireNonNull(request, "request must not be null");
		JsonObject body = buildRequestBody(request);
		URI endpoint = buildEndpointUri();

		HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
				.uri(endpoint)
				.timeout(Duration.ofSeconds(config.timeoutSeconds()))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));

		// Prefer the header over a query parameter so API keys are never leaked in URLs/logs.
		if (!config.apiKey().isEmpty()) {
			reqBuilder.header("x-goog-api-key", config.apiKey());
		}

		HttpResponse<String> response = ProviderHttpHelper.send(http, reqBuilder.build(), cancelled, "Gemini");
		ProviderHttpHelper.ensureSuccess(response, "Gemini", config.apiKey());
		return parseResponse(response.body());
	}

	@Override
	public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled, StreamListener listener)
			throws Exception {
		Objects.requireNonNull(request, "request must not be null");
		JsonObject body = buildRequestBody(request);
		if (!supportsThoughts(config.model())) {
			return stream(body, cancelled, listener);
		}
		JsonObject thinkingConfig = new JsonObject();
		thinkingConfig.addProperty("includeThoughts", config.effort() != Effort.NONE);
		addEffort(thinkingConfig);
		body.getAsJsonObject("generationConfig").add("thinkingConfig", thinkingConfig);
		try {
			return stream(body, cancelled, listener);
		} catch (ProviderException e) {
			boolean effortRejected = config.effort() != Effort.DEFAULT && ProviderHttpHelper.isEffortRejected(e);
			if (!ProviderHttpHelper.isThinkingRejected(e) && !effortRejected) {
				throw e;
			}
			body.getAsJsonObject("generationConfig").remove("thinkingConfig");
			return stream(body, cancelled, listener);
		}
	}

	/** Gemini 2.5 takes a token budget; 3 and later take a level. */
	private void addEffort(JsonObject thinkingConfig) {
		Effort effort = config.effort();
		if (effort == Effort.DEFAULT) {
			return;
		}
		if (majorVersion(config.model()) == 2) {
			// The budgets Google uses for these levels in its OpenAI-compatible API.
			thinkingConfig.addProperty("thinkingBudget", switch (effort) {
				case NONE -> 0;
				case MINIMAL, LOW -> 1_024;
				case MEDIUM -> 8_192;
				default -> 24_576;
			});
		} else if (effort != Effort.NONE) {
			thinkingConfig.addProperty("thinkingLevel", effort.id());
		}
	}

	/** The number after {@code gemini-}, or 0 for names without one. */
	private static int majorVersion(String model) {
		Matcher version = VERSION.matcher(model);
		return version.find() ? Integer.parseInt(version.group(1)) : 0;
	}

	/** Gemini reasons from 2.5 on, and rejects the thinking settings on models that do not. */
	static boolean supportsThoughts(String model) {
		String id = model.startsWith("models/") ? model.substring("models/".length()) : model;
		if (!id.startsWith("gemini-")) {
			return false;
		}
		Matcher version = VERSION.matcher(id);
		if (!version.lookingAt()) {
			return true;
		}
		int major = Integer.parseInt(version.group(1));
		int minor = version.group(2) == null ? 0 : Integer.parseInt(version.group(2));
		return major > 2 || (major == 2 && minor >= 5);
	}

	private LlmResponse stream(JsonObject body, AtomicBoolean cancelled, StreamListener listener) throws Exception {
		String encodedModel = URLEncoder.encode(config.model(), StandardCharsets.UTF_8).replace("+", "%20");
		URI endpoint = URI.create(
				config.resolvedBaseUrl() + "/v1beta/models/" + encodedModel + ":streamGenerateContent?alt=sse"
		);

		HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
				.uri(endpoint)
				.timeout(Duration.ofSeconds(config.timeoutSeconds()))
				.header("Content-Type", "application/json")
				.header("Accept", "text/event-stream")
				.POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
		if (!config.apiKey().isEmpty()) {
			reqBuilder.header("x-goog-api-key", config.apiKey());
		}

		GeminiStreamAccumulator acc = new GeminiStreamAccumulator(listener, config.model());
		ProviderHttpHelper.streamSse(http, reqBuilder.build(), cancelled, "Gemini", config.apiKey(), acc::accept);
		return acc.build();
	}

	static final class GeminiStreamAccumulator {
		private final StreamListener listener;
		private final StringBuilder text = new StringBuilder();
		private final List<ContentBlock.ToolCall> toolCalls = new ArrayList<>();
		private String stopReason = "STOP";
		private boolean sawCandidate;
		private boolean finished;
		private int cachedTokens;
		private int inputTokens;
		private int outputTokens;
		private int thoughtTokens;
		private int thoughtChars;

		/** The model being read, stored with its thought signatures. */
		private final String model;

		GeminiStreamAccumulator(StreamListener listener) {
			this(listener, "");
		}

		GeminiStreamAccumulator(StreamListener listener, String model) {
			this.listener = listener != null ? listener : StreamListener.NONE;
			this.model = model;
		}

		int thoughtChars() {
			return thoughtChars;
		}

		int thoughtTokens() {
			return thoughtTokens;
		}

		void accept(String jsonLine) {
			JsonObject chunk = ProviderHttpHelper.parseJsonObject(jsonLine, "Gemini stream");
			if (chunk.has("usageMetadata") && chunk.get("usageMetadata").isJsonObject()) {
				JsonObject u = chunk.getAsJsonObject("usageMetadata");
				inputTokens = ProviderHttpHelper.optionalInt(u, "promptTokenCount", inputTokens);
				cachedTokens = ProviderHttpHelper.optionalInt(u, "cachedContentTokenCount", cachedTokens);
				outputTokens = ProviderHttpHelper.optionalInt(u, "candidatesTokenCount", outputTokens);
				thoughtTokens = ProviderHttpHelper.optionalInt(u, "thoughtsTokenCount", thoughtTokens);
			}
			if (chunk.has("promptFeedback") && chunk.get("promptFeedback").isJsonObject()) {
				String blockReason = ProviderHttpHelper.optionalString(
						chunk.getAsJsonObject("promptFeedback"), "blockReason", "");
				if (!blockReason.isEmpty()) {
					stopReason = "BLOCKED:" + blockReason;
					finished = true;
				}
			}
			if (!chunk.has("candidates") || !chunk.get("candidates").isJsonArray()) {
				return;
			}
			JsonArray candidates = chunk.getAsJsonArray("candidates");
			if (candidates.isEmpty() || !candidates.get(0).isJsonObject()) {
				return;
			}
			sawCandidate = true;
			JsonObject candidate = candidates.get(0).getAsJsonObject();
			String finish = ProviderHttpHelper.optionalString(candidate, "finishReason", "");
			if (!finish.isEmpty()) {
				stopReason = finish;
				finished = true;
			}
			JsonObject content = candidate.has("content") && candidate.get("content").isJsonObject()
					? candidate.getAsJsonObject("content")
					: null;
			if (content == null || !content.has("parts") || !content.get("parts").isJsonArray()) {
				return;
			}
			for (JsonElement elem : content.getAsJsonArray("parts")) {
				if (!elem.isJsonObject()) {
					continue;
				}
				JsonObject part = elem.getAsJsonObject();
				if (part.has("text") && !part.get("text").isJsonNull()) {
					boolean isThought = part.has("thought")
							&& part.get("thought").isJsonPrimitive()
							&& part.get("thought").getAsBoolean();
					String t = part.get("text").getAsString();
					if (isThought) {
						thoughtChars += t.length();
						listener.onReasoning(t);
					} else if (!t.isEmpty()) {
						text.append(t);
						listener.onText(t);
					}
				} else if (part.has("functionCall") && part.get("functionCall").isJsonObject()) {
					JsonObject fc = part.getAsJsonObject("functionCall");
					String name = ProviderHttpHelper.optionalString(fc, "name", "");
					if (name.isBlank()) {
						continue;
					}
					listener.onToolCall();
					toolCalls.add(toolCall(name, fc, part, model));
				}
			}
		}

		LlmResponse build() {
			if (!finished) {
				throw ErrorClassifier.truncatedStream("Gemini");
			}
			List<ContentBlock> blocks = new ArrayList<>();
			if (!text.isEmpty()) {
				blocks.add(new ContentBlock.Text(text.toString()));
			}
			blocks.addAll(toolCalls);
			String finalStopReason = stopReason;
			if (!sawCandidate && "STOP".equals(finalStopReason)) {
				finalStopReason = "NO_CANDIDATES";
			}
			if (blocks.isEmpty() && (thoughtChars > 0 || thoughtTokens > 0)) {
				finalStopReason += " (thoughtChars=" + thoughtChars + ", thoughtTokens=" + thoughtTokens + ")";
			}
			// promptTokenCount includes the cached ones.
			return new LlmResponse(blocks, finalStopReason, new LlmResponse.Usage(
					Math.max(0, inputTokens - cachedTokens), outputTokens, cachedTokens, 0));
		}
	}

	/**
	 * A thought signature is the model's reasoning, so it is stored as {@code model|signature} and only
	 * goes back to that model. {@code |} is not a base64 character.
	 */
	private static ContentBlock.ToolCall toolCall(
			String name, JsonObject functionCall, JsonObject part, String model) {
		JsonElement args = functionCall.get("args");
		String signature = ProviderHttpHelper.optionalString(part, "thoughtSignature", "");
		return ProviderHttpHelper.toolCall(
				UUID.randomUUID().toString(),
				name,
				args == null || args.isJsonNull() ? "" : args.toString(),
				signature.isEmpty() || model.isEmpty() ? signature : model + "|" + signature);
	}

	/** The signature to send, or empty if another model wrote it. Ones saved without a model are kept. */
	private String ownSignature(String stored) {
		int split = stored.indexOf('|');
		if (split < 0) {
			return stored;
		}
		return stored.substring(0, split).equals(config.model()) ? stored.substring(split + 1) : "";
	}

	URI buildEndpointUri() {
		String encodedModel = URLEncoder.encode(config.model(), StandardCharsets.UTF_8).replace("+", "%20");
		return URI.create(config.resolvedBaseUrl() + "/v1beta/models/" + encodedModel + ":generateContent");
	}

	JsonObject buildRequestBody(LlmRequest request) {
		JsonObject root = new JsonObject();

		JsonObject generationConfig = new JsonObject();
		generationConfig.addProperty("maxOutputTokens", request.maxTokens());
		root.add("generationConfig", generationConfig);

		if (!request.systemPrompt().isBlank()) {
			JsonObject sysPart = new JsonObject();
			sysPart.addProperty("text", request.systemPrompt());
			JsonArray sysParts = new JsonArray();
			sysParts.add(sysPart);
			JsonObject sysInstr = new JsonObject();
			sysInstr.add("parts", sysParts);
			root.add("systemInstruction", sysInstr);
		}

		// Merge consecutive same-role messages so parallel tool results are sent as one user turn,
		// and place inlineData images AFTER all functionResponse parts.
		JsonArray contents = new JsonArray();
		JsonArray pendingPrimary = null;
		JsonArray pendingDeferred = null;
		String previousRole = null;

		for (Message msg : request.messages()) {
			String role = msg.role() == Role.ASSISTANT ? "model" : "user";
			if (!role.equals(previousRole)) {
				if (pendingPrimary != null) {
					flushGeminiTurn(contents, previousRole, pendingPrimary, pendingDeferred);
				}
				pendingPrimary = new JsonArray();
				pendingDeferred = new JsonArray();
				previousRole = role;
			}

			for (ContentBlock block : msg.blocks()) {
				switch (block) {
					case ContentBlock.Text t -> {
						if (t.text().isEmpty()) {
							continue;
						}
						JsonObject p = new JsonObject();
						p.addProperty("text", t.text());
						if ("user".equals(role)) {
							pendingDeferred.add(p);
						} else {
							pendingPrimary.add(p);
						}
					}
					case ContentBlock.Thinking t -> {
						// Gemini carries its reasoning in the tool call's thoughtSignature instead.
					}
					case ContentBlock.Image img -> {
						JsonObject inlineData = new JsonObject();
						inlineData.addProperty("mimeType", img.mimeType());
						inlineData.addProperty("data", img.base64Data());
						JsonObject p = new JsonObject();
						p.add("inlineData", inlineData);
						pendingDeferred.add(p);
					}
					case ContentBlock.ToolCall c -> {
						JsonObject fc = new JsonObject();
						fc.addProperty("name", c.name());
						fc.add("args", c.arguments());
						JsonObject p = new JsonObject();
						p.add("functionCall", fc);
						String signature = ownSignature(c.thoughtSignature());
						if (signature.isEmpty() && majorVersion(config.model()) >= 3 && !hasFunctionCall(pendingPrimary)) {
							// Gemini 3 rejects a step whose first call has no signature; this is Google's
							// documented stand-in for calls another model made.
							signature = "skip_thought_signature_validator";
						}
						if (!signature.isEmpty()) {
							p.addProperty("thoughtSignature", signature);
						}
						pendingPrimary.add(p);
					}
					case ContentBlock.ToolResult r -> {
						JsonObject resp = new JsonObject();
						resp.addProperty("content", r.content());
						resp.addProperty("isError", r.isError());
						JsonObject fr = new JsonObject();
						fr.addProperty("name", r.toolName());
						fr.add("response", resp);
						JsonObject p = new JsonObject();
						p.add("functionResponse", fr);
						pendingPrimary.add(p);
					}
				}
			}
		}
		if (pendingPrimary != null) {
			flushGeminiTurn(contents, previousRole, pendingPrimary, pendingDeferred);
		}
		root.add("contents", contents);

		if (!request.tools().isEmpty()) {
			JsonArray decls = new JsonArray();
			for (ToolRegistry.ToolSpec spec : request.tools()) {
				JsonObject d = new JsonObject();
				d.addProperty("name", spec.name());
				d.addProperty("description", spec.description());
				JsonObject schema = spec.parametersSchema();
				if (hasNonEmptyProperties(schema)) {
					d.add("parameters", schema);
				}
				decls.add(d);
			}
			JsonObject toolWrapper = new JsonObject();
			toolWrapper.add("functionDeclarations", decls);
			JsonArray tools = new JsonArray();
			tools.add(toolWrapper);
			root.add("tools", tools);
		}

		return root;
	}

	private static boolean hasFunctionCall(JsonArray parts) {
		return parts.asList().stream().anyMatch(part -> part.getAsJsonObject().has("functionCall"));
	}

	private static void flushGeminiTurn(
			JsonArray contents,
			String role,
			JsonArray primaryParts,
			JsonArray deferredParts
	) {
		JsonArray parts = new JsonArray();
		for (JsonElement elem : primaryParts) {
			parts.add(elem);
		}
		for (JsonElement elem : deferredParts) {
			parts.add(elem);
		}
		if (parts.isEmpty()) {
			return;
		}
		JsonObject obj = new JsonObject();
		obj.addProperty("role", role);
		obj.add("parts", parts);
		contents.add(obj);
	}

	private static boolean hasNonEmptyProperties(JsonObject schema) {
		return schema != null
				&& schema.has("properties")
				&& schema.get("properties").isJsonObject()
				&& !schema.getAsJsonObject("properties").isEmpty();
	}

	LlmResponse parseResponse(String rawJson) {
		JsonObject root = ProviderHttpHelper.parseJsonObject(rawJson, "Gemini");
		JsonArray candidates = root.has("candidates") && root.get("candidates").isJsonArray()
				? root.getAsJsonArray("candidates")
				: null;
		if (candidates == null || candidates.isEmpty()) {
			if (root.has("promptFeedback") && root.get("promptFeedback").isJsonObject()) {
				String blockReason = ProviderHttpHelper.optionalString(
						root.getAsJsonObject("promptFeedback"), "blockReason", "");
				if (!blockReason.isEmpty()) {
					return new LlmResponse(List.of(), "BLOCKED:" + blockReason, parseUsage(root));
				}
			}
			throw new IllegalStateException("Gemini response contained no candidates: " + ProviderHttpHelper.truncateBody(rawJson));
		}

		JsonElement first = candidates.get(0);
		if (!first.isJsonObject()) {
			throw new IllegalStateException("Gemini response candidate[0] was not an object");
		}
		JsonObject candidate = first.getAsJsonObject();
		JsonObject content = candidate.has("content") && candidate.get("content").isJsonObject()
				? candidate.getAsJsonObject("content")
				: null;
		List<ContentBlock> blocks = new ArrayList<>();

		if (content != null && content.has("parts") && content.get("parts").isJsonArray()) {
			for (JsonElement elem : content.getAsJsonArray("parts")) {
				if (!elem.isJsonObject()) {
					continue;
				}
				JsonObject part = elem.getAsJsonObject();
				if (part.has("text") && !part.get("text").isJsonNull()) {
					boolean isThought = part.has("thought")
							&& part.get("thought").isJsonPrimitive()
							&& part.get("thought").getAsBoolean();
					String text = part.get("text").getAsString();
					if (!isThought && !text.isEmpty()) {
						blocks.add(new ContentBlock.Text(text));
					}
				} else if (part.has("functionCall") && part.get("functionCall").isJsonObject()) {
					JsonObject fc = part.getAsJsonObject("functionCall");
					String name = ProviderHttpHelper.optionalString(fc, "name", "");
					if (name.isBlank()) {
						throw new IllegalStateException("Gemini functionCall missing name");
					}
					// Only compaction comes this way, and it offers no tools.
					blocks.add(toolCall(name, fc, part, ""));
				}
			}
		}

		String stopReason = ProviderHttpHelper.optionalString(candidate, "finishReason", "STOP");
		return new LlmResponse(blocks, stopReason, parseUsage(root));
	}

	private static LlmResponse.Usage parseUsage(JsonObject root) {
		if (root.has("usageMetadata") && root.get("usageMetadata").isJsonObject()) {
			JsonObject u = root.getAsJsonObject("usageMetadata");
			int in = ProviderHttpHelper.optionalInt(u, "promptTokenCount", 0);
			int cached = ProviderHttpHelper.optionalInt(u, "cachedContentTokenCount", 0);
			int out = ProviderHttpHelper.optionalInt(u, "candidatesTokenCount", 0);
			return new LlmResponse.Usage(Math.max(0, in - cached), out, cached, 0);
		}
		return LlmResponse.Usage.EMPTY;
	}
}
