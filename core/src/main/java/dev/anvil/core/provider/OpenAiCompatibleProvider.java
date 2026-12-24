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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Adapter for the OpenAI Chat Completions API and compatible endpoints:
 * OpenAI, OpenRouter, Groq, DeepSeek, Ollama, LM Studio, vLLM, etc.
 */
public final class OpenAiCompatibleProvider implements LlmProvider {

	private static final Gson GSON = new Gson();
	private final ProviderConfig config;
	private final HttpClient http;

	public OpenAiCompatibleProvider(ProviderConfig config) {
		this(config, ProviderHttpHelper.defaultClient());
	}

	OpenAiCompatibleProvider(ProviderConfig config, HttpClient http) {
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
		JsonObject body = buildRequestBody(request);
		String endpoint = config.resolvedBaseUrl() + "/chat/completions";

		HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
				.uri(URI.create(endpoint))
				.timeout(Duration.ofSeconds(config.timeoutSeconds()))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));

		if (!config.apiKey().isEmpty()) {
			reqBuilder.header("Authorization", "Bearer " + config.apiKey());
		}

		HttpResponse<String> response = ProviderHttpHelper.send(http, reqBuilder.build(), cancelled, "OpenAI-compatible");
		ProviderHttpHelper.ensureSuccess(response, "OpenAI-compatible", config.apiKey());
		return parseResponse(response.body());
	}

	@Override
	public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled, StreamListener listener)
			throws Exception {
		Objects.requireNonNull(request, "request must not be null");
		JsonObject body = buildRequestBody(request);
		body.addProperty("stream", true);
		String endpoint = config.resolvedBaseUrl() + "/chat/completions";

		HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
				.uri(URI.create(endpoint))
				.timeout(Duration.ofSeconds(config.timeoutSeconds()))
				.header("Content-Type", "application/json")
				.header("Accept", "text/event-stream")
				.POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
		if (!config.apiKey().isEmpty()) {
			reqBuilder.header("Authorization", "Bearer " + config.apiKey());
		}

		OpenAiStreamAccumulator acc = new OpenAiStreamAccumulator(listener);
		ProviderHttpHelper.streamSse(http, reqBuilder.build(), cancelled, "OpenAI-compatible", config.apiKey(), acc::accept);
		return acc.build();
	}

	static final class OpenAiStreamAccumulator {
		private final StreamListener listener;
		private final StringBuilder text = new StringBuilder();
		private final Map<Integer, ToolFragment> toolFragments = new TreeMap<>();
		private String stopReason = "stop";

		OpenAiStreamAccumulator(StreamListener listener) {
			this.listener = listener != null ? listener : StreamListener.NONE;
		}

		void accept(String jsonLine) {
			JsonObject chunk = ProviderHttpHelper.parseJsonObject(jsonLine, "OpenAI-compatible stream");
			if (chunk.has("error") && chunk.get("error").isJsonObject()) {
				throw ErrorClassifier.fromStreamError(chunk.getAsJsonObject("error"), "OpenAI-compatible", "");
			}
			if (!chunk.has("choices") || !chunk.get("choices").isJsonArray()) {
				return;
			}
			JsonArray choices = chunk.getAsJsonArray("choices");
			if (choices.isEmpty() || !choices.get(0).isJsonObject()) {
				return;
			}
			JsonObject choice = choices.get(0).getAsJsonObject();
			String finish = ProviderHttpHelper.optionalString(choice, "finish_reason", "");
			if (!finish.isEmpty()) {
				stopReason = finish;
			}
			if (!choice.has("delta") || !choice.get("delta").isJsonObject()) {
				return;
			}
			JsonObject delta = choice.getAsJsonObject("delta");
			String reasoning = reasoningText(delta);
			if (!reasoning.isEmpty()) {
				listener.onReasoning(reasoning);
			}
			String content = ProviderHttpHelper.optionalString(delta, "content", "");
			if (!content.isEmpty()) {
				text.append(content);
				listener.onText(content);
			}
			if (delta.has("tool_calls") && delta.get("tool_calls").isJsonArray()) {
				listener.onToolCall();
				for (JsonElement elem : delta.getAsJsonArray("tool_calls")) {
					if (!elem.isJsonObject()) {
						continue;
					}
					JsonObject tc = elem.getAsJsonObject();
					int idx = ProviderHttpHelper.optionalInt(tc, "index", 0);
					ToolFragment frag = toolFragments.computeIfAbsent(idx, k -> new ToolFragment());
					String id = ProviderHttpHelper.optionalString(tc, "id", "");
					if (!id.isEmpty()) {
						frag.id = id;
					}
					if (tc.has("function") && tc.get("function").isJsonObject()) {
						JsonObject fn = tc.getAsJsonObject("function");
						String name = ProviderHttpHelper.optionalString(fn, "name", "");
						if (!name.isEmpty()) {
							frag.name += name;
						}
						String argsPart = ProviderHttpHelper.optionalString(fn, "arguments", "");
						if (!argsPart.isEmpty()) {
							frag.arguments.append(argsPart);
						}
					}
				}
			}
		}

		/**
		 * Reasoning has no standard field here: OpenRouter, Groq, and Ollama use {@code reasoning}, DeepSeek
		 * and vLLM {@code reasoning_content}. Some send several at once, so only the first is used.
		 */
		private static String reasoningText(JsonObject delta) {
			String text = ProviderHttpHelper.optionalString(delta, "reasoning", "");
			if (text.isEmpty()) {
				text = ProviderHttpHelper.optionalString(delta, "reasoning_content", "");
			}
			if (!text.isEmpty() || !delta.has("reasoning_details") || !delta.get("reasoning_details").isJsonArray()) {
				return text;
			}
			StringBuilder details = new StringBuilder();
			for (JsonElement elem : delta.getAsJsonArray("reasoning_details")) {
				if (elem.isJsonObject()) {
					JsonObject detail = elem.getAsJsonObject();
					details.append(ProviderHttpHelper.optionalString(detail, "text", ""));
					details.append(ProviderHttpHelper.optionalString(detail, "summary", ""));
				}
			}
			return details.toString();
		}

		LlmResponse build() {
			List<ContentBlock> blocks = new ArrayList<>();
			if (!text.isEmpty()) {
				blocks.add(new ContentBlock.Text(text.toString()));
			}
			for (ToolFragment frag : toolFragments.values()) {
				if (frag.name.isBlank()) {
					continue;
				}
				String rawArgs = frag.arguments.toString();
				JsonObject parsedArgs = rawArgs.isBlank()
						? new JsonObject()
						: ProviderHttpHelper.parseJsonObject(
								rawArgs,
								"OpenAI-compatible streamed tool arguments (finish_reason=" + stopReason + ")"
						);
				String id = frag.id.isBlank() ? UUID.randomUUID().toString() : frag.id;
				blocks.add(new ContentBlock.ToolCall(id, frag.name, parsedArgs));
			}
			return new LlmResponse(blocks, stopReason, LlmResponse.Usage.EMPTY);
		}

		private static final class ToolFragment {
			String id = "";
			String name = "";
			final StringBuilder arguments = new StringBuilder();
		}
	}

	JsonObject buildRequestBody(LlmRequest request) {
		JsonObject root = new JsonObject();
		root.addProperty("model", config.model());
		if ("openai".equals(config.type())) {
			root.addProperty("max_completion_tokens", request.maxTokens());
		} else {
			root.addProperty("max_tokens", request.maxTokens());
		}

		JsonArray messages = new JsonArray();
		if (!request.systemPrompt().isBlank()) {
			JsonObject sys = new JsonObject();
			sys.addProperty("role", "system");
			sys.addProperty("content", request.systemPrompt());
			messages.add(sys);
		}

		List<ContentBlock.Image> pendingToolImages = new ArrayList<>();

		for (Message msg : request.messages()) {
			if (msg.role() == Role.TOOL) {
				for (ContentBlock block : msg.blocks()) {
					if (block instanceof ContentBlock.ToolResult tr) {
						JsonObject toolMsg = new JsonObject();
						toolMsg.addProperty("role", "tool");
						toolMsg.addProperty("tool_call_id", tr.toolCallId());
						toolMsg.addProperty("content", tr.content());
						messages.add(toolMsg);
					} else if (block instanceof ContentBlock.Image img) {
						pendingToolImages.add(img);
					}
				}
				continue;
			}

			// Flush any images returned by tool results as a follow-up user message
			// (OpenAI Chat Completions tool messages only accept text content).
			if (!pendingToolImages.isEmpty()) {
				messages.add(imageUserMessage(pendingToolImages));
				pendingToolImages.clear();
			}

			JsonObject obj = new JsonObject();
			obj.addProperty("role", msg.role().name().toLowerCase(Locale.ROOT));

			String text = msg.plainText();
			List<ContentBlock.ToolCall> toolCalls = msg.toolCalls();
			List<ContentBlock.Image> images = msg.blocks().stream()
					.filter(ContentBlock.Image.class::isInstance)
					.map(ContentBlock.Image.class::cast)
					.toList();

			if (!images.isEmpty()) {
				JsonArray contentArr = new JsonArray();
				if (!text.isEmpty()) {
					JsonObject textPart = new JsonObject();
					textPart.addProperty("type", "text");
					textPart.addProperty("text", text);
					contentArr.add(textPart);
				}
				for (ContentBlock.Image img : images) {
					contentArr.add(imageUrlPart(img));
				}
				obj.add("content", contentArr);
			} else if (!text.isEmpty() || toolCalls.isEmpty()) {
				obj.addProperty("content", text);
			}

			if (!toolCalls.isEmpty()) {
				JsonArray callsArr = new JsonArray();
				for (ContentBlock.ToolCall call : toolCalls) {
					JsonObject fn = new JsonObject();
					fn.addProperty("name", call.name());
					fn.addProperty("arguments", GSON.toJson(call.arguments()));

					JsonObject callObj = new JsonObject();
					callObj.addProperty("id", call.id());
					callObj.addProperty("type", "function");
					callObj.add("function", fn);
					callsArr.add(callObj);
				}
				obj.add("tool_calls", callsArr);
			}
			messages.add(obj);
		}
		if (!pendingToolImages.isEmpty()) {
			messages.add(imageUserMessage(pendingToolImages));
		}
		root.add("messages", messages);

		if (!request.tools().isEmpty()) {
			JsonArray tools = new JsonArray();
			for (ToolRegistry.ToolSpec spec : request.tools()) {
				JsonObject fn = new JsonObject();
				fn.addProperty("name", spec.name());
				fn.addProperty("description", spec.description());
				fn.add("parameters", spec.parametersSchema());

				JsonObject toolObj = new JsonObject();
				toolObj.addProperty("type", "function");
				toolObj.add("function", fn);
				tools.add(toolObj);
			}
			root.add("tools", tools);
		}

		return root;
	}

	private static JsonObject imageUserMessage(List<ContentBlock.Image> images) {
		JsonArray parts = new JsonArray();
		for (ContentBlock.Image img : images) {
			parts.add(imageUrlPart(img));
		}
		JsonObject msg = new JsonObject();
		msg.addProperty("role", "user");
		msg.add("content", parts);
		return msg;
	}

	private static JsonObject imageUrlPart(ContentBlock.Image img) {
		JsonObject url = new JsonObject();
		url.addProperty("url", "data:" + img.mimeType() + ";base64," + img.base64Data());
		JsonObject part = new JsonObject();
		part.addProperty("type", "image_url");
		part.add("image_url", url);
		return part;
	}

	LlmResponse parseResponse(String rawJson) {
		JsonObject root = ProviderHttpHelper.parseJsonObject(rawJson, "OpenAI-compatible");
		JsonArray choices = root.has("choices") && root.get("choices").isJsonArray()
				? root.getAsJsonArray("choices")
				: null;
		if (choices == null || choices.isEmpty()) {
			throw new IllegalStateException("LLM response contained no choices: " + ProviderHttpHelper.truncateBody(rawJson));
		}

		JsonElement firstChoice = choices.get(0);
		if (!firstChoice.isJsonObject()) {
			throw new IllegalStateException("LLM response choice[0] was not an object");
		}
		JsonObject choice = firstChoice.getAsJsonObject();
		JsonObject message = choice.has("message") && choice.get("message").isJsonObject()
				? choice.getAsJsonObject("message")
				: null;
		if (message == null) {
			throw new IllegalStateException("LLM response choice[0] contained no message object");
		}

		String stopReason = ProviderHttpHelper.optionalString(choice, "finish_reason", "stop");

		List<ContentBlock> blocks = new ArrayList<>();
		String text = ProviderHttpHelper.optionalString(message, "content", "");
		if (!text.isEmpty()) {
			blocks.add(new ContentBlock.Text(text));
		}

		if (message.has("tool_calls") && message.get("tool_calls").isJsonArray()) {
			for (JsonElement elem : message.getAsJsonArray("tool_calls")) {
				if (!elem.isJsonObject()) {
					continue;
				}
				JsonObject callObj = elem.getAsJsonObject();
				String id = ProviderHttpHelper.optionalString(callObj, "id", UUID.randomUUID().toString());
				JsonObject fn = callObj.has("function") && callObj.get("function").isJsonObject()
						? callObj.getAsJsonObject("function")
						: null;
				if (fn == null) {
					throw new IllegalStateException("Tool call missing 'function' object: " + callObj);
				}
				String name = ProviderHttpHelper.optionalString(fn, "name", "");
				if (name.isBlank()) {
					throw new IllegalStateException("Tool call missing function name: " + callObj);
				}
				String argsStr = ProviderHttpHelper.optionalString(fn, "arguments", "{}");
				JsonObject args = argsStr.isBlank()
						? new JsonObject()
						: ProviderHttpHelper.parseJsonObject(
								argsStr,
								"OpenAI-compatible tool arguments (finish_reason=" + stopReason + ")"
						);
				blocks.add(new ContentBlock.ToolCall(id, name, args));
			}
		}

		LlmResponse.Usage usage = LlmResponse.Usage.EMPTY;
		if (root.has("usage") && root.get("usage").isJsonObject()) {
			JsonObject u = root.getAsJsonObject("usage");
			int in = ProviderHttpHelper.optionalInt(u, "prompt_tokens", 0);
			int out = ProviderHttpHelper.optionalInt(u, "completion_tokens", 0);
			usage = new LlmResponse.Usage(in, out);
		}

		return new LlmResponse(blocks, stopReason, usage);
	}
}
