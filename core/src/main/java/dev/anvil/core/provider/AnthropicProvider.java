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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Adapter for the Anthropic Messages API (Claude).
 */
public final class AnthropicProvider implements LlmProvider {

	private static final Gson GSON = new Gson();
	private static final String ANTHROPIC_VERSION = "2023-06-01";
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
	public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled, Consumer<String> onTextDelta)
			throws Exception {
		Objects.requireNonNull(request, "request must not be null");
		JsonObject body = buildRequestBody(request);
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

		AnthropicStreamAccumulator acc = new AnthropicStreamAccumulator(onTextDelta);
		ProviderHttpHelper.streamSse(http, reqBuilder.build(), cancelled, "Anthropic", config.apiKey(), acc::accept);
		return acc.build();
	}

	static final class AnthropicStreamAccumulator {
		private final Consumer<String> onTextDelta;
		private final Map<Integer, StringBuilder> textBlocks = new TreeMap<>();
		private final Map<Integer, ToolFragment> toolBlocks = new TreeMap<>();
		private String stopReason = "end_turn";

		AnthropicStreamAccumulator(Consumer<String> onTextDelta) {
			this.onTextDelta = onTextDelta != null ? onTextDelta : s -> {};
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
								onTextDelta.accept(initial);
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
								onTextDelta.accept(part);
							}
						} else if ("input_json_delta".equals(dType)) {
							String partial = ProviderHttpHelper.optionalString(delta, "partial_json", "");
							ToolFragment frag = toolBlocks.get(idx);
							if (frag != null && !partial.isEmpty()) {
								frag.json.append(partial);
							}
						}
					}
				}
				case "message_delta" -> {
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

		LlmResponse build() {
			List<ContentBlock> blocks = new ArrayList<>();
			for (StringBuilder sb : textBlocks.values()) {
				if (!sb.isEmpty()) {
					blocks.add(new ContentBlock.Text(sb.toString()));
				}
			}
			for (ToolFragment frag : toolBlocks.values()) {
				if (frag.id.isBlank() || frag.name.isBlank()) {
					continue;
				}
				String raw = frag.json.toString();
				JsonObject args = !raw.isBlank()
						? ProviderHttpHelper.parseJsonObject(raw, "Anthropic streamed tool_use input")
						: (frag.fallbackInput != null ? frag.fallbackInput : new JsonObject());
				blocks.add(new ContentBlock.ToolCall(frag.id, frag.name, args));
			}
			return new LlmResponse(blocks, stopReason, LlmResponse.Usage.EMPTY);
		}

		private static final class ToolFragment {
			String id = "";
			String name = "";
			JsonObject fallbackInput;
			final StringBuilder json = new StringBuilder();
		}
	}

	JsonObject buildRequestBody(LlmRequest request) {
		JsonObject root = new JsonObject();
		root.addProperty("model", config.model());
		root.addProperty("max_tokens", request.maxTokens());

		if (!request.systemPrompt().isBlank()) {
			root.addProperty("system", request.systemPrompt());
		}

		// Anthropic requires strictly alternating user/assistant roles, and requires ALL
		// tool_result blocks in a user turn to appear BEFORE any sibling text/image blocks.
		JsonArray messages = new JsonArray();
		JsonArray pendingContent = null;
		JsonArray pendingToolResults = null;
		JsonArray pendingOtherBlocks = null;
		String previousRole = null;

		for (Message msg : request.messages()) {
			String role = msg.role() == Role.ASSISTANT ? "assistant" : "user";
			if (!role.equals(previousRole)) {
				if (pendingContent != null) {
					flushAnthropicTurn(messages, previousRole, pendingContent, pendingToolResults, pendingOtherBlocks);
				}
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
						b.addProperty("id", c.id());
						b.addProperty("name", c.name());
						b.add("input", c.arguments());
						pendingContent.add(b);
					}
					case ContentBlock.ToolResult r -> {
						JsonObject b = new JsonObject();
						b.addProperty("type", "tool_result");
						b.addProperty("tool_use_id", r.toolCallId());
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
			flushAnthropicTurn(messages, previousRole, pendingContent, pendingToolResults, pendingOtherBlocks);
		}
		root.add("messages", messages);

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

		return root;
	}

	private static void flushAnthropicTurn(
			JsonArray messages,
			String role,
			JsonArray assistantBlocks,
			JsonArray toolResults,
			JsonArray otherBlocks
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
						throw new IllegalStateException("Anthropic tool_use block missing id or name: " + b);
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
			int in = ProviderHttpHelper.optionalInt(u, "input_tokens", 0);
			int out = ProviderHttpHelper.optionalInt(u, "output_tokens", 0);
			usage = new LlmResponse.Usage(in, out);
		}

		return new LlmResponse(blocks, stopReason, usage);
	}
}
