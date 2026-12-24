package dev.anvil.core.provider;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;
import dev.anvil.core.tool.ToolRegistry;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Adapter for OpenAI's own Responses API, following pi and opencode. Newer OpenAI models only accept
 * tools here, and only here is reasoning summarized. Compatible servers use
 * {@link OpenAiCompatibleProvider}.
 *
 * <p>Requests are stateless ({@code store: false}): the whole conversation goes along every time,
 * including the encrypted reasoning, and OpenAI keeps none of it.
 */
public final class OpenAiResponsesProvider implements LlmProvider {

	private static final Gson GSON = new Gson();
	private static final String LABEL = "OpenAI";
	private static final int MIN_OUTPUT_TOKENS = 16;
	private static final Pattern GPT_VERSION = Pattern.compile("gpt-(\\d+)");
	private static final Pattern O_SERIES = Pattern.compile("o\\d.*");

	private final ProviderConfig config;
	private final HttpClient http;
	/** Set once OpenAI refuses summaries, which it does for unverified organizations on some models. */
	private volatile boolean summariesRefused;

	public OpenAiResponsesProvider(ProviderConfig config) {
		this(config, ProviderHttpHelper.defaultClient());
	}

	OpenAiResponsesProvider(ProviderConfig config, HttpClient http) {
		this.config = Objects.requireNonNull(config, "config must not be null");
		this.http = Objects.requireNonNull(http, "http must not be null");
	}

	@Override
	public String name() {
		return config.type() + ":" + config.model();
	}

	@Override
	public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) throws Exception {
		Objects.requireNonNull(request, "request must not be null");
		HttpResponse<String> response = ProviderHttpHelper.send(
				http, httpRequest(buildRequestBody(request, true)), cancelled, LABEL);
		ProviderHttpHelper.ensureSuccess(response, LABEL, config.apiKey());
		return parseResponse(response.body());
	}

	@Override
	public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled, StreamListener listener)
			throws Exception {
		Objects.requireNonNull(request, "request must not be null");
		JsonObject body = buildRequestBody(request, true);
		addReasoning(body, !summariesRefused);
		try {
			return stream(body, cancelled, listener);
		} catch (ProviderException e) {
			if (!ProviderHttpHelper.isThinkingRejected(e) && !ProviderHttpHelper.isEffortRejected(e)) {
				throw e;
			}
			if (e.redactedBody().toLowerCase(Locale.ROOT).contains("summar")) {
				summariesRefused = true;
			}
			return stream(buildRequestBody(request, false), cancelled, listener);
		}
	}

	private LlmResponse stream(JsonObject body, AtomicBoolean cancelled, StreamListener listener) throws Exception {
		body.addProperty("stream", true);
		ResponseAccumulator acc = new ResponseAccumulator(listener, binding(), config.apiKey());
		ProviderHttpHelper.streamSse(http, httpRequest(body), cancelled, LABEL, config.apiKey(), acc::accept);
		return acc.build();
	}

	private HttpRequest httpRequest(JsonObject body) {
		return HttpRequest.newBuilder()
				.uri(URI.create(config.resolvedBaseUrl() + "/responses"))
				.timeout(Duration.ofSeconds(config.timeoutSeconds()))
				.header("Content-Type", "application/json")
				.header("Authorization", "Bearer " + config.apiKey())
				.POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
				.build();
	}

	/** Reasoning only makes sense to the model that produced it. */
	private String binding() {
		return "openai:" + config.model();
	}

	/**
	 * Turns on reasoning summaries for models that reason; the rest reject the setting. With the default
	 * effort, GPT-5 models get medium like in opencode, because several of them do not reason at all
	 * otherwise.
	 */
	private void addReasoning(JsonObject body, boolean summaries) {
		String model = config.model().toLowerCase(Locale.ROOT);
		Effort effort = config.effort();
		if (effort == Effort.DEFAULT && !supportsReasoning(model)) {
			return;
		}
		JsonObject reasoning = new JsonObject();
		if (effort != Effort.DEFAULT) {
			reasoning.addProperty("effort", effort.id());
		} else if (model.contains("gpt-5") && !model.contains("gpt-5-pro")) {
			reasoning.addProperty("effort", "medium");
		}
		// With no reasoning there is nothing to summarize.
		if (summaries && effort != Effort.NONE) {
			reasoning.addProperty("summary", "auto");
		}
		if (!reasoning.isEmpty()) {
			body.add("reasoning", reasoning);
		}
	}

	static boolean supportsReasoning(String model) {
		String id = model.toLowerCase(Locale.ROOT);
		Matcher gpt = GPT_VERSION.matcher(id);
		return O_SERIES.matcher(id).matches()
				|| (gpt.lookingAt() && Integer.parseInt(gpt.group(1)) >= 5 && !id.contains("-chat"));
	}

	JsonObject buildRequestBody(LlmRequest request, boolean replayReasoning) {
		JsonObject root = new JsonObject();
		root.addProperty("model", config.model());
		root.addProperty("store", false);
		// Keeps a conversation's requests on the same cache, as pi and opencode do. OpenAI caps it at 64.
		if (!request.sessionId().isEmpty()) {
			String key = request.sessionId();
			root.addProperty("prompt_cache_key", key.substring(0, Math.min(64, key.length())));
		}
		root.addProperty("max_output_tokens", Math.max(MIN_OUTPUT_TOKENS, request.maxTokens()));
		if (!request.systemPrompt().isBlank()) {
			root.addProperty("instructions", request.systemPrompt());
		}

		JsonArray input = new JsonArray();
		for (Message msg : request.messages()) {
			switch (msg.role()) {
				case ASSISTANT -> addAssistantItems(input, msg, replayReasoning);
				case TOOL -> addToolOutput(input, msg);
				default -> addUserMessage(input, msg);
			}
		}
		root.add("input", input);

		if (!request.tools().isEmpty()) {
			JsonArray tools = new JsonArray();
			for (ToolRegistry.ToolSpec spec : request.tools()) {
				JsonObject tool = new JsonObject();
				tool.addProperty("type", "function");
				tool.addProperty("name", spec.name());
				tool.addProperty("description", spec.description());
				tool.add("parameters", spec.parametersSchema());
				// Unlike Chat Completions, leaving this out makes OpenAI rewrite the schema as strict.
				tool.addProperty("strict", false);
				tools.add(tool);
			}
			root.add("tools", tools);
		}
		return root;
	}

	/**
	 * Reasoning goes back exactly as it came. Calls and messages leave out their optional ids, because
	 * OpenAI would then insist on the reasoning they were paired with, which may have been left out.
	 */
	private void addAssistantItems(JsonArray input, Message msg, boolean replayReasoning) {
		for (ContentBlock block : msg.blocks()) {
			switch (block) {
				case ContentBlock.Thinking t -> {
					// OpenAI ignores reasoning whose earlier conversation changed, so it needs no check here.
					if (replayReasoning && t.binding().equals(binding())) {
						input.add(JsonParser.parseString(t.redactedData()));
					}
				}
				case ContentBlock.Text t -> {
					if (!t.text().isEmpty()) {
						JsonObject item = new JsonObject();
						item.addProperty("role", "assistant");
						item.addProperty("content", t.text());
						if (!t.phase().isEmpty()) {
							item.addProperty("phase", t.phase());
						}
						input.add(item);
					}
				}
				case ContentBlock.ToolCall c -> {
					JsonObject item = new JsonObject();
					item.addProperty("type", "function_call");
					item.addProperty("call_id", c.id());
					item.addProperty("name", c.name());
					item.addProperty("arguments", GSON.toJson(c.arguments()));
					input.add(item);
				}
				case ContentBlock.Image img -> {
					// Models do not produce images here.
				}
				case ContentBlock.ToolResult r -> {
					// Tool results live in TOOL messages.
				}
			}
		}
	}

	private static void addToolOutput(JsonArray input, Message msg) {
		List<ContentBlock.Image> images = images(msg);
		for (ContentBlock block : msg.blocks()) {
			if (!(block instanceof ContentBlock.ToolResult result)) {
				continue;
			}
			JsonObject item = new JsonObject();
			item.addProperty("type", "function_call_output");
			item.addProperty("call_id", result.toolCallId());
			// A placeholder for a pruned image arrives as extra text next to the result.
			String extra = msg.plainText();
			String text = extra.isEmpty() ? result.content() : result.content() + "\n" + extra;
			if (images.isEmpty()) {
				item.addProperty("output", text);
			} else {
				JsonArray output = new JsonArray();
				if (!text.isBlank()) {
					output.add(textPart(text));
				}
				images.forEach(img -> output.add(imagePart(img)));
				item.add("output", output);
			}
			input.add(item);
		}
	}

	private static void addUserMessage(JsonArray input, Message msg) {
		JsonArray content = new JsonArray();
		if (!msg.plainText().isEmpty()) {
			content.add(textPart(msg.plainText()));
		}
		images(msg).forEach(img -> content.add(imagePart(img)));
		if (content.isEmpty()) {
			return;
		}
		JsonObject item = new JsonObject();
		item.addProperty("role", msg.role() == Role.SYSTEM ? "developer" : "user");
		item.add("content", content);
		input.add(item);
	}

	private static List<ContentBlock.Image> images(Message msg) {
		return msg.blocks().stream()
				.filter(ContentBlock.Image.class::isInstance)
				.map(ContentBlock.Image.class::cast)
				.toList();
	}

	private static JsonObject textPart(String text) {
		JsonObject part = new JsonObject();
		part.addProperty("type", "input_text");
		part.addProperty("text", text);
		return part;
	}

	private static JsonObject imagePart(ContentBlock.Image img) {
		JsonObject part = new JsonObject();
		part.addProperty("type", "input_image");
		part.addProperty("image_url", "data:" + img.mimeType() + ";base64," + img.base64Data());
		return part;
	}

	LlmResponse parseResponse(String rawJson) throws IOException {
		JsonObject response = ProviderHttpHelper.parseJsonObject(rawJson, LABEL);
		ResponseAccumulator acc = new ResponseAccumulator(StreamListener.NONE, binding(), config.apiKey());
		JsonArray output = ProviderHttpHelper.optionalArray(response, "output");
		for (int i = 0; i < output.size(); i++) {
			acc.finishItem(i, output.get(i).getAsJsonObject());
		}
		acc.finishResponse(response);
		return acc.build();
	}

	/** Rebuilds a reply from stream events. An item only counts once OpenAI reports it as done. */
	static final class ResponseAccumulator {
		private final StreamListener listener;
		private final String binding;
		private final String apiKey;
		private final Map<Integer, ContentBlock> blocks = new TreeMap<>();
		private String stopReason = "";
		private LlmResponse.Usage usage = LlmResponse.Usage.EMPTY;

		ResponseAccumulator(StreamListener listener, String binding, String apiKey) {
			this.listener = listener != null ? listener : StreamListener.NONE;
			this.binding = binding;
			this.apiKey = apiKey;
		}

		void accept(String jsonLine) {
			JsonObject event = ProviderHttpHelper.parseJsonObject(jsonLine, LABEL + " stream");
			switch (ProviderHttpHelper.optionalString(event, "type", "")) {
				case "response.output_item.added" -> {
					switch (ProviderHttpHelper.optionalString(ProviderHttpHelper.optionalObject(event, "item"), "type", "")) {
						case "reasoning" -> listener.onReasoning("");
						case "function_call" -> listener.onToolCall();
						default -> {
						}
					}
				}
				case "response.reasoning_summary_part.added" -> {
					if (ProviderHttpHelper.optionalInt(event, "summary_index", 0) > 0) {
						listener.onReasoning("\n\n");
					}
				}
				case "response.reasoning_summary_text.delta" ->
						listener.onReasoning(ProviderHttpHelper.optionalString(event, "delta", ""));
				case "response.output_text.delta", "response.refusal.delta" ->
						listener.onText(ProviderHttpHelper.optionalString(event, "delta", ""));
				case "response.output_item.done" -> finishItem(
						ProviderHttpHelper.optionalInt(event, "output_index", blocks.size()),
						ProviderHttpHelper.optionalObject(event, "item"));
				case "response.completed", "response.incomplete", "response.failed" ->
						finishResponse(ProviderHttpHelper.optionalObject(event, "response"));
				case "error" -> throw ErrorClassifier.fromStreamError(
						event.has("error") ? ProviderHttpHelper.optionalObject(event, "error") : event, LABEL, apiKey);
				default -> {
				}
			}
		}

		void finishItem(int index, JsonObject item) {
			switch (ProviderHttpHelper.optionalString(item, "type", "")) {
				case "reasoning" -> {
					listener.onReasoning("");
					// Without the encrypted payload there is nothing the model could read back.
					if (!ProviderHttpHelper.optionalString(item, "encrypted_content", "").isEmpty()) {
						blocks.put(index, new ContentBlock.Thinking(
								joined(item, "summary"), "", GSON.toJson(item), binding));
					}
				}
				case "message" -> {
					String text = joined(item, "content");
					if (!text.isEmpty()) {
						blocks.put(index, new ContentBlock.Text(
								text, ProviderHttpHelper.optionalString(item, "phase", "")));
					}
				}
				case "function_call" -> {
					String callId = ProviderHttpHelper.optionalString(item, "call_id", "");
					String name = ProviderHttpHelper.optionalString(item, "name", "");
					if (callId.isBlank() || name.isBlank()) {
						throw new IllegalStateException("OpenAI function_call missing call_id or name");
					}
					blocks.put(index, ProviderHttpHelper.toolCall(
							callId, name, ProviderHttpHelper.optionalString(item, "arguments", ""), ""));
				}
				default -> {
				}
			}
		}

		void finishResponse(JsonObject response) {
			String status = ProviderHttpHelper.optionalString(response, "status", "completed");
			if ("failed".equals(status)) {
				throw ErrorClassifier.fromStreamError(
						ProviderHttpHelper.optionalObject(response, "error"), LABEL, apiKey);
			}
			String reason = ProviderHttpHelper.optionalString(
					ProviderHttpHelper.optionalObject(response, "incomplete_details"), "reason", "");
			stopReason = "max_output_tokens".equals(reason) ? "length" : reason.isEmpty() ? status : reason;
			JsonObject u = ProviderHttpHelper.optionalObject(response, "usage");
			// input_tokens includes both cache counts.
			JsonObject details = ProviderHttpHelper.optionalObject(u, "input_tokens_details");
			int cached = ProviderHttpHelper.optionalInt(details, "cached_tokens", 0);
			int written = ProviderHttpHelper.optionalInt(details, "cache_write_tokens", 0);
			usage = new LlmResponse.Usage(
					Math.max(0, ProviderHttpHelper.optionalInt(u, "input_tokens", 0) - cached - written),
					ProviderHttpHelper.optionalInt(u, "output_tokens", 0),
					cached,
					written);
		}

		LlmResponse build() throws IOException {
			if (stopReason.isEmpty()) {
				throw new IOException("OpenAI stream ended before the response was complete");
			}
			return new LlmResponse(new ArrayList<>(blocks.values()), stopReason, usage);
		}

		private static String joined(JsonObject item, String field) {
			StringBuilder out = new StringBuilder();
			for (JsonElement part : ProviderHttpHelper.optionalArray(item, field)) {
				JsonObject obj = part.getAsJsonObject();
				String text = ProviderHttpHelper.optionalString(
						obj, "text", ProviderHttpHelper.optionalString(obj, "refusal", ""));
				if (!out.isEmpty() && "summary".equals(field)) {
					out.append("\n\n");
				}
				out.append(text);
			}
			return out.toString();
		}
	}
}
