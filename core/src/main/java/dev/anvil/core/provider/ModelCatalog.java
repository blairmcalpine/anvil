package dev.anvil.core.provider;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads each provider's model list. Models that cannot chat with tools are left out when the list says
 * so; the player can still type any model ID. The API key only ever travels in a header.
 */
public final class ModelCatalog {

	private static final int TIMEOUT_SECONDS = 20;
	/** Guards against a server that keeps saying there is another page. */
	private static final int MAX_PAGES = 20;
	/** Ollama needs one request per model for its details. */
	private static final int MAX_OLLAMA_DETAILS = 60;

	/** Name parts of models that are not for chat, for lists that carry no capabilities. */
	private static final Pattern NOT_CHAT = Pattern.compile(
			"embedding|audio|-tts|^tts-|whisper|transcribe|image|dall-e|moderation|realtime|sora|"
					+ "babbage|davinci|-instruct|orpheus|guard");
	private static final Pattern NUM_CTX = Pattern.compile("(?m)^num_ctx\\s+(\\d+)");
	/** Documented as refusing to turn thinking off, whatever the capabilities say. */
	private static final Pattern THINKING_ALWAYS_ON = Pattern.compile("claude-(opus|sonnet)-5-[56].*");

	private final ProviderConfig config;
	private final HttpClient http;
	private final AtomicBoolean cancelled;

	private ModelCatalog(ProviderConfig config, HttpClient http, AtomicBoolean cancelled) {
		this.config = config;
		this.http = http;
		this.cancelled = cancelled;
	}

	/** Blocks, so call it off the render thread. */
	public static List<ModelInfo> fetch(ProviderConfig config, AtomicBoolean cancelled) throws Exception {
		ModelCatalog catalog = new ModelCatalog(config, ProviderHttpHelper.defaultClient(), cancelled);
		return switch (config.type()) {
			case "anthropic" -> catalog.anthropic();
			case "gemini" -> catalog.gemini();
			case "openrouter" -> catalog.openRouter();
			case "ollama" -> catalog.ollama();
			default -> catalog.openAi();
		};
	}

	/** The provider's name in error messages. */
	static String label(String providerType) {
		return switch (providerType) {
			case "openai-compatible" -> "OpenAI-compatible";
			default -> ProviderPreset.detect(providerType, "").map(ProviderPreset::displayName).orElse(providerType);
		};
	}

	/** OpenAI, Groq, and compatible servers. Only the id is standard; other fields are read if present. */
	private List<ModelInfo> openAi() throws Exception {
		List<ModelInfo> models = new ArrayList<>();
		String after = "";
		for (int page = 0; page < MAX_PAGES; page++) {
			JsonObject root = get("/models" + (after.isEmpty() ? "" : "?after=" + encode(after)));
			for (JsonObject model : objects(root, "data")) {
				String id = string(model, "id");
				boolean active = !model.has("active") || bool(model, "active");
				boolean filtered = !"openai-compatible".equals(config.type())
						&& NOT_CHAT.matcher(id.toLowerCase(Locale.ROOT)).find();
				if (id.isEmpty() || !active || filtered) {
					continue;
				}
				models.add(new ModelInfo(id, id,
						firstNumber(model, "context_window", "context_length", "max_context_length"),
						firstNumber(model, "max_completion_tokens", "max_output_tokens"),
						null, null, null, null, 0));
			}
			after = string(root, "last_id");
			if (!bool(root, "has_more") || after.isEmpty()) {
				break;
			}
		}
		return models;
	}

	private List<ModelInfo> anthropic() throws Exception {
		List<ModelInfo> models = new ArrayList<>();
		String after = "";
		for (int page = 0; page < MAX_PAGES; page++) {
			JsonObject root = get("/v1/models?limit=1000" + (after.isEmpty() ? "" : "&after_id=" + encode(after)));
			for (JsonObject model : objects(root, "data")) {
				String id = string(model, "id");
				if (id.isEmpty() || "retired".equals(string(model, "lifecycle"))) {
					continue;
				}
				JsonObject capabilities = ProviderHttpHelper.optionalObject(model, "capabilities");
				models.add(new ModelInfo(id, string(model, "display_name"),
						number(model, "max_input_tokens"),
						number(model, "max_tokens"),
						null,
						supported(capabilities, "image_input"),
						anthropicEfforts(id, capabilities),
						null, 0));
			}
			after = string(root, "last_id");
			if (!bool(root, "has_more") || after.isEmpty()) {
				break;
			}
		}
		return models;
	}

	private static List<Effort> anthropicEfforts(String id, JsonObject capabilities) {
		JsonObject thinking = ProviderHttpHelper.optionalObject(capabilities, "thinking");
		JsonObject effort = ProviderHttpHelper.optionalObject(capabilities, "effort");
		if (thinking.isEmpty() && effort.isEmpty()) {
			return null;
		}
		JsonObject types = ProviderHttpHelper.optionalObject(thinking, "types");
		boolean adaptive = Boolean.TRUE.equals(supported(types, "adaptive"));
		List<Effort> efforts = new ArrayList<>();
		for (Effort level : List.of(Effort.LOW, Effort.MEDIUM, Effort.HIGH, Effort.XHIGH, Effort.MAX)) {
			if (Boolean.TRUE.equals(supported(effort, level.id()))) {
				efforts.add(level);
			}
		}
		// Claude 4.5 and older have no effort setting, but take a thinking budget, which the levels pick.
		if (efforts.isEmpty() && !adaptive && Boolean.TRUE.equals(supported(types, "enabled"))) {
			efforts.addAll(List.of(Effort.LOW, Effort.MEDIUM, Effort.HIGH));
		}
		if (adaptive && !efforts.isEmpty() && Boolean.TRUE.equals(supported(types, "disabled"))
				&& !THINKING_ALWAYS_ON.matcher(id).matches()) {
			efforts.addFirst(Effort.NONE);
		}
		return efforts;
	}

	private List<ModelInfo> gemini() throws Exception {
		List<ModelInfo> models = new ArrayList<>();
		String token = "";
		for (int page = 0; page < MAX_PAGES; page++) {
			JsonObject root = get("/v1beta/models?pageSize=1000"
					+ (token.isEmpty() ? "" : "&pageToken=" + encode(token)));
			for (JsonObject model : objects(root, "models")) {
				String id = string(model, "name").replaceFirst("^models/", "");
				boolean chats = ProviderHttpHelper.optionalArray(model, "supportedGenerationMethods").asList().stream()
						.anyMatch(method -> "generateContent".equals(method.getAsString()));
				if (id.isEmpty() || !chats || NOT_CHAT.matcher(id).find()) {
					continue;
				}
				boolean noThinking = model.has("thinking") && !bool(model, "thinking");
				models.add(new ModelInfo(id, string(model, "displayName"),
						number(model, "inputTokenLimit"),
						number(model, "outputTokenLimit"),
						null, null,
						noThinking ? List.of() : null,
						null, 0));
			}
			token = string(root, "nextPageToken");
			if (token.isEmpty()) {
				break;
			}
		}
		return models;
	}

	private List<ModelInfo> openRouter() throws Exception {
		List<ModelInfo> models = new ArrayList<>();
		for (JsonObject model : objects(get("/models"), "data")) {
			String id = string(model, "id");
			Boolean tools = contains(model, "supported_parameters", "tools");
			if (id.isEmpty() || Boolean.FALSE.equals(tools)) {
				continue;
			}
			JsonObject top = ProviderHttpHelper.optionalObject(model, "top_provider");
			models.add(new ModelInfo(id, string(model, "name"),
					number(model, "context_length"),
					number(top, "max_completion_tokens"),
					tools,
					contains(ProviderHttpHelper.optionalObject(model, "architecture"), "input_modalities", "image"),
					openRouterEfforts(model),
					price(ProviderHttpHelper.optionalObject(model, "pricing")),
					0));
		}
		return models;
	}

	/** As its reasoning docs describe: no object or no list means no selection, and a null list means all. */
	private static List<Effort> openRouterEfforts(JsonObject model) {
		JsonObject reasoning = ProviderHttpHelper.optionalObject(model, "reasoning");
		if (!reasoning.has("supported_efforts")) {
			return List.of();
		}
		List<Effort> efforts = new ArrayList<>();
		JsonElement listed = reasoning.get("supported_efforts");
		for (Effort level : Effort.values()) {
			boolean offered = listed.isJsonNull() || Boolean.TRUE.equals(contains(reasoning, "supported_efforts", level.id()));
			if (level != Effort.DEFAULT && offered) {
				efforts.add(level);
			}
		}
		if (bool(reasoning, "mandatory")) {
			efforts.remove(Effort.NONE);
		}
		return efforts;
	}

	/** Dollars per million tokens. Routers report -1, meaning it varies. */
	private static String price(JsonObject pricing) {
		String input = perMillion(string(pricing, "prompt"));
		String output = perMillion(string(pricing, "completion"));
		return input == null || output == null ? null : "$" + input + " in, $" + output + " out per 1M";
	}

	private static String perMillion(String perToken) {
		try {
			BigDecimal value = new BigDecimal(perToken).movePointRight(6);
			return value.signum() < 0
					? null
					: value.setScale(3, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
		} catch (NumberFormatException e) {
			return null;
		}
	}

	/**
	 * Ollama's own API, since its OpenAI-style list has only names. The window a model runs with depends
	 * on how the server was started, so only an explicit {@code num_ctx} counts as known.
	 */
	private List<ModelInfo> ollama() throws Exception {
		String root = config.resolvedBaseUrl().replaceFirst("/v1$", "");
		List<ModelInfo> models = new ArrayList<>();
		int asked = 0;
		for (JsonObject listed : objects(send(request(root + "/api/tags").GET()), "models")) {
			String id = string(listed, "model").isEmpty() ? string(listed, "name") : string(listed, "model");
			if (id.isEmpty()) {
				continue;
			}
			ModelInfo model = ModelInfo.unknown(id);
			if (asked++ < MAX_OLLAMA_DETAILS) {
				JsonObject body = new JsonObject();
				body.addProperty("model", id);
				try {
					model = ollamaModel(id, send(request(root + "/api/show")
							.header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString(body.toString()))));
				} catch (ProviderException e) {
					// One broken model should not hide the rest.
				}
			}
			if (model != null) {
				models.add(model);
			}
		}
		return models;
	}

	/** {@code null} for a model that cannot chat with tools. */
	private static ModelInfo ollamaModel(String id, JsonObject show) {
		Boolean completion = contains(show, "capabilities", "completion");
		Boolean tools = contains(show, "capabilities", "tools");
		if (Boolean.FALSE.equals(completion) || Boolean.FALSE.equals(tools)) {
			return null;
		}
		Matcher configured = NUM_CTX.matcher(string(show, "parameters"));
		int context = configured.find() ? Integer.parseInt(configured.group(1)) : 0;
		JsonObject info = ProviderHttpHelper.optionalObject(show, "model_info");
		int trained = info.keySet().stream()
				.filter(key -> key.endsWith(".context_length"))
				.mapToInt(key -> number(info, key))
				.findFirst()
				.orElse(0);
		return new ModelInfo(id, id, context, 0, tools, contains(show, "capabilities", "vision"),
				ollamaEfforts(show), null, trained);
	}

	/** {@code thinking.values} holds level names, or booleans for models that only switch it on and off. */
	private static List<Effort> ollamaEfforts(JsonObject show) {
		JsonObject thinking = ProviderHttpHelper.optionalObject(show, "thinking");
		if (thinking.isEmpty()) {
			return Boolean.FALSE.equals(contains(show, "capabilities", "thinking")) ? List.of() : null;
		}
		List<Effort> efforts = new ArrayList<>();
		for (JsonElement value : ProviderHttpHelper.optionalArray(thinking, "values")) {
			String text = value.getAsString();
			Effort level = "false".equals(text) ? Effort.NONE : Effort.parse(text);
			if (level != Effort.DEFAULT && !efforts.contains(level)) {
				efforts.add(level);
			}
		}
		efforts.sort(null);
		return efforts;
	}

	private JsonObject get(String path) throws IOException, InterruptedException {
		return send(request(config.resolvedBaseUrl() + path).GET());
	}

	private HttpRequest.Builder request(String url) {
		HttpRequest.Builder builder = HttpRequest.newBuilder()
				.uri(URI.create(url))
				.timeout(Duration.ofSeconds(TIMEOUT_SECONDS));
		if (!config.apiKey().isEmpty()) {
			switch (config.type()) {
				case "anthropic" -> builder.header("x-api-key", config.apiKey());
				case "gemini" -> builder.header("x-goog-api-key", config.apiKey());
				default -> builder.header("Authorization", "Bearer " + config.apiKey());
			}
		}
		if ("anthropic".equals(config.type())) {
			builder.header("anthropic-version", "2023-06-01");
		}
		return builder;
	}

	private JsonObject send(HttpRequest.Builder request) throws IOException, InterruptedException {
		String label = label(config.type());
		HttpResponse<String> response = ProviderHttpHelper.send(http, request.build(), cancelled, label);
		ProviderHttpHelper.ensureSuccess(response, label, config.apiKey());
		return ProviderHttpHelper.parseJsonObject(response.body(), label);
	}

	private static List<JsonObject> objects(JsonObject root, String field) {
		// A missing list is a different API at this address, not an empty catalog.
		if (!root.has(field) || !root.get(field).isJsonArray()) {
			throw new IllegalStateException("Model list has no '" + field + "' array");
		}
		JsonArray array = root.getAsJsonArray(field);
		return array.asList().stream().filter(JsonElement::isJsonObject).map(JsonElement::getAsJsonObject).toList();
	}

	private static String string(JsonObject object, String field) {
		return ProviderHttpHelper.optionalString(object, field, "");
	}

	private static int number(JsonObject object, String field) {
		return ProviderHttpHelper.optionalInt(object, field, 0);
	}

	private static int firstNumber(JsonObject object, String... fields) {
		for (String field : fields) {
			if (number(object, field) > 0) {
				return number(object, field);
			}
		}
		return 0;
	}

	private static boolean bool(JsonObject object, String field) {
		return object.has(field) && object.get(field).isJsonPrimitive() && object.get(field).getAsBoolean();
	}

	/** {@code capabilities.<name>.supported}, or {@code null} if the list does not say. */
	private static Boolean supported(JsonObject capabilities, String name) {
		JsonObject capability = ProviderHttpHelper.optionalObject(capabilities, name);
		return capability.has("supported") ? bool(capability, "supported") : null;
	}

	/** Whether the string array {@code field} has {@code value}, or {@code null} if there is no such array. */
	private static Boolean contains(JsonObject object, String field, String value) {
		if (!object.has(field) || !object.get(field).isJsonArray()) {
			return null;
		}
		return object.getAsJsonArray(field).asList().stream()
				.anyMatch(element -> element.isJsonPrimitive() && value.equals(element.getAsString()));
	}

	private static String encode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}
}
