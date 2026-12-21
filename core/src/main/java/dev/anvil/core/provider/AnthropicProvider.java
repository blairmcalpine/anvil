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
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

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
		ProviderHttpHelper.ensureSuccess(response, "Anthropic");
		return parseResponse(response.body());
	}

	JsonObject buildRequestBody(LlmRequest request) {
		JsonObject root = new JsonObject();
		root.addProperty("model", config.model());
		root.addProperty("max_tokens", request.maxTokens());

		if (!request.systemPrompt().isBlank()) {
			root.addProperty("system", request.systemPrompt());
		}

		// Anthropic requires strictly alternating user/assistant roles, so consecutive
		// tool results (and adjacent user messages) are merged into one message.
		JsonArray messages = new JsonArray();
		JsonObject previousMsg = null;
		String previousRole = null;

		for (Message msg : request.messages()) {
			String role = msg.role() == Role.ASSISTANT ? "assistant" : "user";
			JsonArray content;
			if (role.equals(previousRole) && previousMsg != null) {
				content = previousMsg.getAsJsonArray("content");
			} else {
				JsonObject obj = new JsonObject();
				obj.addProperty("role", role);
				content = new JsonArray();
				obj.add("content", content);
				messages.add(obj);
				previousMsg = obj;
				previousRole = role;
			}

			for (ContentBlock block : msg.blocks()) {
				switch (block) {
					case ContentBlock.Text t -> {
						JsonObject b = new JsonObject();
						b.addProperty("type", "text");
						b.addProperty("text", t.text());
						content.add(b);
					}
					case ContentBlock.Image img -> {
						JsonObject source = new JsonObject();
						source.addProperty("type", "base64");
						source.addProperty("media_type", img.mimeType());
						source.addProperty("data", img.base64Data());
						JsonObject b = new JsonObject();
						b.addProperty("type", "image");
						b.add("source", source);
						content.add(b);
					}
					case ContentBlock.ToolCall c -> {
						JsonObject b = new JsonObject();
						b.addProperty("type", "tool_use");
						b.addProperty("id", c.id());
						b.addProperty("name", c.name());
						b.add("input", c.arguments());
						content.add(b);
					}
					case ContentBlock.ToolResult r -> {
						JsonObject b = new JsonObject();
						b.addProperty("type", "tool_result");
						b.addProperty("tool_use_id", r.toolCallId());
						b.addProperty("content", r.content());
						if (r.isError()) {
							b.addProperty("is_error", true);
						}
						content.add(b);
					}
				}
			}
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
					blocks.add(new ContentBlock.Text(ProviderHttpHelper.optionalString(b, "text", "")));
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
