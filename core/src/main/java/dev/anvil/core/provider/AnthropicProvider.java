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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Adapter for the Anthropic Messages API (Claude).
 */
public final class AnthropicProvider implements LlmProvider {

	private static final Gson GSON = new Gson();
	private static final String ANTHROPIC_VERSION = "2023-06-01";
	private static final Pattern SAFE_TOOL_ID = Pattern.compile("[a-zA-Z0-9_-]+");
	/** The smallest budget the API accepts. */
	private static final int MIN_THINKING_BUDGET = 1_024;
	/** A one or two digit minor version, so the date in {@code claude-opus-4-20250514} is not taken for one. */
	private static final Pattern VERSION =
			Pattern.compile("claude-[a-z]+-(\\d{1,2})(?!\\d)(?:[-.](\\d{1,2})(?!\\d))?");
	private final ProviderConfig config;
	private final HttpClient http;

	public AnthropicProvider(ProviderConfig config) {
		this(config, ProviderHttpHelper.defaultClient());
	}

	AnthropicProvider(ProviderConfig config, HttpClient http) {
		this.config = Objects.requireNonNull(config, "config must not be null");
		this.http = Objects.requireNonNull(http, "http must not be null");
	}

	@Override
	public String name() {
		return "anthropic:" + config.model();
	}

	@Override
	public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) throws Exception {
		Objects.requireNonNull(request, "request must not be null");
		JsonObject body = buildRequestBody(request);
		String endpoint = config.resolvedBaseUrl() + "/v1/messages";

		HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
				.uri(URI.create(endpoint))
				.timeout(Duration.ofSeconds(config.timeoutSeconds()))
				.header("Content-Type", "application/json")
				.header("anthropic-version", ANTHROPIC_VERSION)
				.POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));

		if (!config.apiKey().isEmpty()) {
			reqBuilder.header("x-api-key", config.apiKey());
		}

		HttpResponse<String> response = ProviderHttpHelper.send(http, reqBuilder.build(), cancelled, "Anthropic");
		ProviderHttpHelper.ensureSuccess(response, "Anthropic", config.apiKey());
		return parseResponse(response.body());
	}

	@Override
	public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled, StreamListener listener)
			throws Exception {
		Objects.requireNonNull(request, "request must not be null");
		Prepared prepared = prepare(request, true);
		addThinking(prepared.body(), request.maxTokens());
		try {
			return stream(prepared, cancelled, listener);
		} catch (ProviderException e) {
			boolean effortRejected = config.effort() != Effort.DEFAULT && ProviderHttpHelper.isEffortRejected(e);
			if (!ProviderHttpHelper.isThinkingRejected(e) && !effortRejected) {
				throw e;
			}
			return stream(prepare(request, false), cancelled, listener);
		}
	}

	/**
	 * Claude 4.6 and later think adaptively and take {@code output_config.effort}. Earlier models only
	 * think when given a token budget, which the effort level picks.
	 */
	private void addThinking(JsonObject body, int maxTokens) {
		Effort effort = config.effort();
		JsonObject thinking = new JsonObject();
		if (supportsAdaptiveThinking(config.model())) {
			if (effort == Effort.NONE) {
				thinking.addProperty("type", "disabled");
			} else {
				thinking.addProperty("type", "adaptive");
				// Newer models return empty thinking blocks unless a summary is requested.
				thinking.addProperty("display", "summarized");
				if (effort != Effort.DEFAULT) {
					addOutputEffort(body, effort);
				}
			}
			body.add("thinking", thinking);
			return;
		}
		if (effort == Effort.DEFAULT || effort == Effort.NONE) {
			return;
		}
		int wanted = switch (effort) {
			case MINIMAL, LOW -> 4_096;
			case MEDIUM -> 10_000;
			default -> 16_000;
		};
		// The budget comes out of max_tokens, so leave room for the answer.
		int budget = Math.min(wanted, maxTokens - MIN_THINKING_BUDGET);
		if (budget >= MIN_THINKING_BUDGET) {
			thinking.addProperty("type", "enabled");
			thinking.addProperty("budget_tokens", budget);
			body.add("thinking", thinking);
		}
		// Opus 4.5 is the one budget model that also takes an effort level.
		if (config.model().contains("opus-4-5")) {
			addOutputEffort(body, effort);
		}
	}

	private static void addOutputEffort(JsonObject body, Effort effort) {
		JsonObject output = new JsonObject();
		output.addProperty("effort", effort.id());
		body.add("output_config", output);
	}

	/** Claude 4.6 and later. Earlier models, and names that are not recognized, reject the setting. */
	static boolean supportsAdaptiveThinking(String model) {
		Matcher version = VERSION.matcher(model);
		if (!version.find()) {
			return false;
		}
		int major = Integer.parseInt(version.group(1));
		int minor = version.group(2) == null ? 0 : Integer.parseInt(version.group(2));
		return major > 4 || (major == 4 && minor >= 6);
	}

	private LlmResponse stream(Prepared prepared, AtomicBoolean cancelled, StreamListener listener) throws Exception {
		JsonObject body = prepared.body();
		body.addProperty("stream", true);
		String endpoint = config.resolvedBaseUrl() + "/v1/messages";

		HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
				.uri(URI.create(endpoint))
				.timeout(Duration.ofSeconds(config.timeoutSeconds()))
				.header("Content-Type", "application/json")
				.header("Accept", "text/event-stream")
				.header("anthropic-version", ANTHROPIC_VERSION)
				.POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
		if (!config.apiKey().isEmpty()) {
			reqBuilder.header("x-api-key", config.apiKey());
		}

		AnthropicStreamAccumulator acc = new AnthropicStreamAccumulator(listener, prepared.prefixHash());
		ProviderHttpHelper.streamSse(http, reqBuilder.build(), cancelled, "Anthropic", config.apiKey(), acc::accept);
		return acc.build();
	}

	static final class AnthropicStreamAccumulator {
		private final StreamListener listener;
		private final String prefixHash;
		private final Map<Integer, ThinkingFragment> thinkingBlocks = new TreeMap<>();
		private final Map<Integer, StringBuilder> textBlocks = new TreeMap<>();
		private final Map<Integer, ToolFragment> toolBlocks = new TreeMap<>();
		private String stopReason = "end_turn";
		private boolean stopped;
		private int inputTokens;
		private int outputTokens;
		private int cacheReadTokens;
		private int cacheWriteTokens;

		AnthropicStreamAccumulator(StreamListener listener) {
			this(listener, "");
		}

		/** @param prefixHash fingerprint of the request being answered, stored on its thinking blocks */
		AnthropicStreamAccumulator(StreamListener listener, String prefixHash) {
			this.listener = listener != null ? listener : StreamListener.NONE;
			this.prefixHash = prefixHash;
		}

		void accept(String jsonLine) {
			JsonObject event = ProviderHttpHelper.parseJsonObject(jsonLine, "Anthropic stream");
			String type = ProviderHttpHelper.optionalString(event, "type", "");
			int idx = ProviderHttpHelper.optionalInt(event, "index", 0);

			switch (type) {
				case "content_block_start" -> {
					if (event.has("content_block") && event.get("content_block").isJsonObject()) {
						JsonObject block = event.getAsJsonObject("content_block");
						String bType = ProviderHttpHelper.optionalString(block, "type", "");
						if ("text".equals(bType)) {
							String initial = ProviderHttpHelper.optionalString(block, "text", "");
							StringBuilder sb = textBlocks.computeIfAbsent(idx, k -> new StringBuilder());
							if (!initial.isEmpty()) {
								sb.append(initial);
								listener.onText(initial);
							}
						} else if ("tool_use".equals(bType)) {
							ToolFragment frag = new ToolFragment();
							frag.id = ProviderHttpHelper.optionalString(block, "id", "");
							frag.name = ProviderHttpHelper.optionalString(block, "name", "");
							if (block.has("input") && block.get("input").isJsonObject()) {
								JsonObject initialInput = block.getAsJsonObject("input");
								if (!initialInput.isEmpty()) {
									frag.fallbackInput = initialInput.deepCopy();
								}
							}
							toolBlocks.put(idx, frag);
							listener.onToolCall();
						} else if ("thinking".equals(bType) || "redacted_thinking".equals(bType)) {
							ThinkingFragment frag = new ThinkingFragment();
							frag.text.append(ProviderHttpHelper.optionalString(block, "thinking", ""));
							frag.signature.append(ProviderHttpHelper.optionalString(block, "signature", ""));
							frag.redactedData = ProviderHttpHelper.optionalString(block, "data", "");
							thinkingBlocks.put(idx, frag);
							listener.onReasoning(frag.text.toString());
						}
					}
				}
				case "content_block_delta" -> {
					if (event.has("delta") && event.get("delta").isJsonObject()) {
						JsonObject delta = event.getAsJsonObject("delta");
						String dType = ProviderHttpHelper.optionalString(delta, "type", "");
						if ("text_delta".equals(dType)) {
							String part = ProviderHttpHelper.optionalString(delta, "text", "");
							if (!part.isEmpty()) {
								textBlocks.computeIfAbsent(idx, k -> new StringBuilder()).append(part);
								listener.onText(part);
							}
						} else if ("input_json_delta".equals(dType)) {
							String partial = ProviderHttpHelper.optionalString(delta, "partial_json", "");
							ToolFragment frag = toolBlocks.get(idx);
							if (frag != null && !partial.isEmpty()) {
								frag.json.append(partial);
							}
						} else if ("thinking_delta".equals(dType)) {
							String part = ProviderHttpHelper.optionalString(delta, "thinking", "");
							ThinkingFragment frag = thinkingBlocks.get(idx);
							if (frag != null) {
								frag.text.append(part);
							}
							listener.onReasoning(part);
						} else if ("signature_delta".equals(dType)) {
							ThinkingFragment frag = thinkingBlocks.get(idx);
							if (frag != null) {
								frag.signature.append(ProviderHttpHelper.optionalString(delta, "signature", ""));
							}
						}
					}
				}
				case "content_block_stop" -> {
					if (thinkingBlocks.containsKey(idx)) {
						listener.onReasoning("");
					}
				}
				case "error" -> throw ErrorClassifier.fromStreamError(
						ProviderHttpHelper.optionalObject(event, "error"), "Anthropic", "");
				case "message_start" -> readUsage(ProviderHttpHelper.optionalObject(
						ProviderHttpHelper.optionalObject(event, "message"), "usage"));
				case "message_stop" -> stopped = true;
				case "message_delta" -> {
					readUsage(ProviderHttpHelper.optionalObject(event, "usage"));
					if (event.has("delta") && event.get("delta").isJsonObject()) {
						String stop = ProviderHttpHelper.optionalString(event.getAsJsonObject("delta"), "stop_reason", "");
						if (!stop.isEmpty()) {
							stopReason = stop;
						}
					}
				}
				default -> {
				}
			}
		}

		/** Counts are running totals, so a later event replaces only the ones it repeats. */
		private void readUsage(JsonObject u) {
			inputTokens = ProviderHttpHelper.optionalInt(u, "input_tokens", inputTokens);
			outputTokens = ProviderHttpHelper.optionalInt(u, "output_tokens", outputTokens);
			cacheReadTokens = ProviderHttpHelper.optionalInt(u, "cache_read_input_tokens", cacheReadTokens);
			cacheWriteTokens = ProviderHttpHelper.optionalInt(u, "cache_creation_input_tokens", cacheWriteTokens);
		}

		LlmResponse build() {
			if (!stopped) {
				throw ErrorClassifier.truncatedStream("Anthropic");
			}
			// Thinking has to go back exactly where it was, so keep the order the blocks arrived in.
			Map<Integer, ContentBlock> blocks = new TreeMap<>();
			thinkingBlocks.forEach((idx, frag) -> {
				// A block cut off before its signature cannot be sent back.
				if (!frag.signature.isEmpty() || !frag.redactedData.isEmpty()) {
					blocks.put(idx, new ContentBlock.Thinking(
							frag.text.toString(), frag.signature.toString(), frag.redactedData, prefixHash));
				}
			});
			textBlocks.forEach((idx, sb) -> {
				if (!sb.isEmpty()) {
					blocks.put(idx, new ContentBlock.Text(sb.toString()));
				}
			});
			for (Map.Entry<Integer, ToolFragment> entry : toolBlocks.entrySet()) {
				ToolFragment frag = entry.getValue();
				if (frag.id.isBlank() || frag.name.isBlank()) {
					continue;
				}
				String raw = frag.json.toString();
				blocks.put(entry.getKey(), raw.isBlank() && frag.fallbackInput != null
						? new ContentBlock.ToolCall(frag.id, frag.name, frag.fallbackInput)
						: ProviderHttpHelper.toolCall(frag.id, frag.name, raw, ""));
			}
			return new LlmResponse(new ArrayList<>(blocks.values()), stopReason,
					new LlmResponse.Usage(inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens));
		}

		private static final class ThinkingFragment {
			final StringBuilder text = new StringBuilder();
			final StringBuilder signature = new StringBuilder();
			String redactedData = "";
		}

		private static final class ToolFragment {
			String id = "";
			String name = "";
			JsonObject fallbackInput;
			final StringBuilder json = new StringBuilder();
		}
	}

	/** @param prefixHash fingerprint of the whole conversation in {@code body} */
	record Prepared(JsonObject body, String prefixHash) {}

	JsonObject buildRequestBody(LlmRequest request) {
		return prepare(request, true).body();
	}

	/**
	 * Builds the request. Thinking goes back only for the turn in progress, where the model still needs
	 * it, and only if nothing before it changed. Pruned images, compaction, and restored sessions all
	 * rewrite earlier messages, and current models reject thinking whose conversation was edited.
	 */
	Prepared prepare(LlmRequest request, boolean replayThinking) {
		JsonObject root = new JsonObject();
		root.addProperty("model", config.model());
		root.addProperty("max_tokens", request.maxTokens());

		if (!request.systemPrompt().isBlank()) {
			root.addProperty("system", request.systemPrompt());
		}

		if (!request.tools().isEmpty()) {
			JsonArray tools = new JsonArray();
			for (ToolRegistry.ToolSpec spec : request.tools()) {
				JsonObject toolObj = new JsonObject();
				toolObj.addProperty("name", spec.name());
				toolObj.addProperty("description", spec.description());
				toolObj.add("input_schema", spec.parametersSchema());
				tools.add(toolObj);
			}
			root.add("tools", tools);
		}

		MessageDigest prefix = sha256();
		// Thinking belongs to the model that produced it, so switching models mid-turn leaves it out.
		update(prefix, root.get("model"));
		update(prefix, root.get("system"));
		update(prefix, root.get("tools"));
		String turnPrefixHash = "";
		int turnStart = currentTurnStart(request.messages());

		// Anthropic requires strictly alternating user/assistant roles, and requires ALL
		// tool_result blocks in a user turn to appear BEFORE any sibling text/image blocks.
		JsonArray messages = new JsonArray();
		JsonArray pendingContent = null;
		JsonArray pendingToolResults = null;
		JsonArray pendingOtherBlocks = null;
		String previousRole = null;

		for (int i = 0; i < request.messages().size(); i++) {
			Message msg = request.messages().get(i);
			String role = msg.role() == Role.ASSISTANT ? "assistant" : "user";
			if (!role.equals(previousRole)) {
				if (pendingContent != null) {
					flushAnthropicTurn(messages, previousRole, pendingContent, pendingToolResults, pendingOtherBlocks, prefix);
				}
				turnPrefixHash = hash(prefix);
				pendingContent = new JsonArray();
				pendingToolResults = new JsonArray();
				pendingOtherBlocks = new JsonArray();
				previousRole = role;
			}

			for (ContentBlock block : msg.blocks()) {
				switch (block) {
					case ContentBlock.Text t -> {
						if (t.text().isEmpty()) {
							continue;
						}
						JsonObject b = new JsonObject();
						b.addProperty("type", "text");
						b.addProperty("text", t.text());
						if ("user".equals(role)) {
							pendingOtherBlocks.add(b);
						} else {
							pendingContent.add(b);
						}
					}
					case ContentBlock.Thinking t -> {
						if (replayThinking && i >= turnStart && t.binding().equals(turnPrefixHash)) {
							pendingContent.add(thinkingJson(t));
						}
					}
					case ContentBlock.Image img -> {
						JsonObject source = new JsonObject();
						source.addProperty("type", "base64");
						source.addProperty("media_type", img.mimeType());
						source.addProperty("data", img.base64Data());
						JsonObject b = new JsonObject();
						b.addProperty("type", "image");
						b.add("source", source);
						pendingOtherBlocks.add(b);
					}
					case ContentBlock.ToolCall c -> {
						JsonObject b = new JsonObject();
						b.addProperty("type", "tool_use");
						b.addProperty("id", toolId(c.id()));
						b.addProperty("name", c.name());
						b.add("input", c.arguments());
						pendingContent.add(b);
					}
					case ContentBlock.ToolResult r -> {
						JsonObject b = new JsonObject();
						b.addProperty("type", "tool_result");
						b.addProperty("tool_use_id", toolId(r.toolCallId()));
						b.addProperty("content", r.content());
						if (r.isError()) {
							b.addProperty("is_error", true);
						}
						pendingToolResults.add(b);
					}
				}
			}
		}
		if (pendingContent != null) {
			flushAnthropicTurn(messages, previousRole, pendingContent, pendingToolResults, pendingOtherBlocks, prefix);
		}
		root.add("messages", messages);

		String prefixHash = hash(prefix);
		// Only now, so that cache markers are never part of what thinking is bound to.
		addCacheBreakpoints(root);
		return new Prepared(root, prefixHash);
	}

	/**
	 * Marks the system prompt, the last tool, and the newest message, as pi and opencode do. Anthropic
	 * then charges about a tenth for everything up to a mark it has seen before, which is nearly all of
	 * a long tool loop.
	 */
	private static void addCacheBreakpoints(JsonObject root) {
		if (root.has("system")) {
			JsonObject block = new JsonObject();
			block.addProperty("type", "text");
			block.add("text", root.get("system"));
			markCached(block);
			JsonArray system = new JsonArray();
			system.add(block);
			root.add("system", system);
		}
		JsonArray tools = ProviderHttpHelper.optionalArray(root, "tools");
		if (!tools.isEmpty()) {
			markCached(tools.get(tools.size() - 1).getAsJsonObject());
		}
		JsonArray messages = root.getAsJsonArray("messages");
		if (messages.isEmpty()) {
			return;
		}
		JsonArray content = messages.get(messages.size() - 1).getAsJsonObject().getAsJsonArray("content");
		for (int i = content.size() - 1; i >= 0; i--) {
			// Thinking must go back exactly as it came, and cannot carry a mark.
			if (!isThinking(content.get(i))) {
				markCached(content.get(i).getAsJsonObject());
				return;
			}
		}
	}

	private static void markCached(JsonObject block) {
		JsonObject cacheControl = new JsonObject();
		cacheControl.addProperty("type", "ephemeral");
		block.add("cache_control", cacheControl);
	}

	/** Index of the player message that began this turn. One right after tool results only steers it. */
	private static int currentTurnStart(List<Message> messages) {
		int i = messages.size() - 1;
		while (i > 0) {
			if (messages.get(i).role() != Role.USER) {
				i--;
				continue;
			}
			// Several in a row were delivered together, so what came before the first of them decides.
			while (i > 0 && messages.get(i - 1).role() == Role.USER) {
				i--;
			}
			if (i == 0 || messages.get(i - 1).role() != Role.TOOL) {
				return i;
			}
			i--;
		}
		return 0;
	}

	/**
	 * Other providers' call ids can hold characters Anthropic rejects, which would fail every later request
	 * after switching to Claude. The hash keeps ids apart that differ only in those characters.
	 */
	static String toolId(String id) {
		return SAFE_TOOL_ID.matcher(id).matches()
				? id
				: id.replaceAll("[^a-zA-Z0-9_-]", "_") + "_" + Integer.toHexString(id.hashCode());
	}

	private static JsonObject thinkingJson(ContentBlock.Thinking thinking) {
		JsonObject b = new JsonObject();
		if (!thinking.redactedData().isEmpty()) {
			b.addProperty("type", "redacted_thinking");
			b.addProperty("data", thinking.redactedData());
			return b;
		}
		b.addProperty("type", "thinking");
		b.addProperty("thinking", thinking.text());
		b.addProperty("signature", thinking.signature());
		return b;
	}

	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required by the Java platform", e);
		}
	}

	private static void update(MessageDigest digest, JsonElement json) {
		digest.update((GSON.toJson(json) + "\n").getBytes(StandardCharsets.UTF_8));
	}

	/** The digest so far, leaving {@code digest} open for more. */
	private static String hash(MessageDigest digest) {
		try {
			return HexFormat.of().formatHex(((MessageDigest) digest.clone()).digest());
		} catch (CloneNotSupportedException e) {
			throw new IllegalStateException("SHA-256 digest is not cloneable", e);
		}
	}

	private static boolean isThinking(JsonElement block) {
		return ProviderHttpHelper.optionalString(block.getAsJsonObject(), "type", "").endsWith("thinking");
	}

	private static void flushAnthropicTurn(
			JsonArray messages,
			String role,
			JsonArray assistantBlocks,
			JsonArray toolResults,
			JsonArray otherBlocks,
			MessageDigest prefix
	) {
		JsonArray content = new JsonArray();
		if ("user".equals(role)) {
			for (JsonElement elem : toolResults) {
				content.add(elem);
			}
			for (JsonElement elem : otherBlocks) {
				content.add(elem);
			}
		} else {
			for (JsonElement elem : assistantBlocks) {
				content.add(elem);
			}
		}
		if (content.isEmpty()) {
			return;
		}
		JsonObject obj = new JsonObject();
		obj.addProperty("role", role);
		obj.add("content", content);
		messages.add(obj);

		// Leaving thinking out is not an edit to the API, so it must not change the fingerprint either.
		JsonArray compared = new JsonArray();
		content.forEach(block -> {
			if (!isThinking(block)) {
				compared.add(block);
			}
		});
		prefix.update(role.getBytes(StandardCharsets.UTF_8));
		update(prefix, compared);
	}

	LlmResponse parseResponse(String rawJson) {
		JsonObject root = ProviderHttpHelper.parseJsonObject(rawJson, "Anthropic");
		List<ContentBlock> blocks = new ArrayList<>();

		if (root.has("content") && root.get("content").isJsonArray()) {
			for (JsonElement elem : root.getAsJsonArray("content")) {
				if (!elem.isJsonObject()) {
					continue;
				}
				JsonObject b = elem.getAsJsonObject();
				String type = ProviderHttpHelper.optionalString(b, "type", "");
				if ("text".equals(type)) {
					String text = ProviderHttpHelper.optionalString(b, "text", "");
					if (!text.isEmpty()) {
						blocks.add(new ContentBlock.Text(text));
					}
				} else if ("tool_use".equals(type)) {
					String id = ProviderHttpHelper.optionalString(b, "id", "");
					String name = ProviderHttpHelper.optionalString(b, "name", "");
					if (id.isBlank() || name.isBlank()) {
						throw new IllegalStateException("Anthropic tool_use block missing id or name");
					}
					JsonObject input = b.has("input") && b.get("input").isJsonObject()
							? b.getAsJsonObject("input")
							: new JsonObject();
					blocks.add(new ContentBlock.ToolCall(id, name, input));
				}
			}
		}

		String stopReason = ProviderHttpHelper.optionalString(root, "stop_reason", "end_turn");

		LlmResponse.Usage usage = LlmResponse.Usage.EMPTY;
		if (root.has("usage") && root.get("usage").isJsonObject()) {
			JsonObject u = root.getAsJsonObject("usage");
			usage = new LlmResponse.Usage(
					ProviderHttpHelper.optionalInt(u, "input_tokens", 0),
					ProviderHttpHelper.optionalInt(u, "output_tokens", 0),
					ProviderHttpHelper.optionalInt(u, "cache_read_input_tokens", 0),
					ProviderHttpHelper.optionalInt(u, "cache_creation_input_tokens", 0));
		}

		return new LlmResponse(blocks, stopReason, usage);
	}
}
