package dev.anvil.mod.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import dev.anvil.core.agent.AgentConfig;
import dev.anvil.core.agent.RetryPolicy;
import dev.anvil.core.permission.PermissionDecision;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.provider.ProviderConfig;
import dev.anvil.core.provider.ProviderPreset;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Immutable configuration stored in {@code config/anvil/anvil.json} (gitignored).
 * Supports OpenAI, any OpenAI-compatible URL (OpenRouter, Groq, Ollama, LM Studio),
 * Anthropic (Claude), and Google Gemini.
 */
public record AnvilConfig(
		String provider,
		String baseUrl,
		String apiKey,
		String model,
		int maxSteps,
		int contextTokenBudget,
		int maxRetries,
		int maxRetainedImages,
		boolean llmCompaction,
		Map<String, String> permissions
) {
	private static final Logger LOG = Logger.getLogger(AnvilConfig.class.getName());
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	public static final String DEFAULT_PROVIDER = "openai";
	public static final String DEFAULT_MODEL = "gpt-4.1";
	public static final int DEFAULT_MAX_STEPS = AgentConfig.DEFAULT_MAX_STEPS;
	/** Zero means the model's own budget, from {@link dev.anvil.core.provider.ModelLimits}. */
	public static final int DEFAULT_CONTEXT_TOKEN_BUDGET = 0;
	/**
	 * Anvil used to write every setting into anvil.json, so a saved 32,000 is almost always the old
	 * default rather than a choice. Keeping it would pin every existing player to a small budget.
	 */
	private static final int OLD_DEFAULT_CONTEXT_TOKEN_BUDGET = 32_000;
	private static final int OLD_DEFAULT_MAX_STEPS = 20;
	/**
	 * Added on save. A file without it predates the current defaults, and its step limit of 20 and
	 * {@code llmCompaction: false} were written by Anvil, not chosen, so they cannot be told apart from
	 * a choice. Both take the new default once; anything set after that is kept.
	 */
	private static final String VERSION_KEY = "configVersion";
	private static final int VERSION = 2;
	public static final int DEFAULT_MAX_RETRIES = RetryPolicy.DEFAULT_MAX_ATTEMPTS;
	public static final int DEFAULT_MAX_RETAINED_IMAGES = 2;

	public AnvilConfig {
		provider = provider == null || provider.isBlank() ? DEFAULT_PROVIDER : provider.trim();
		baseUrl = baseUrl == null ? "" : baseUrl.trim();
		apiKey = apiKey == null ? "" : apiKey.trim();
		model = model == null || model.isBlank() ? DEFAULT_MODEL : model.trim();
		maxSteps = maxSteps <= 0 ? DEFAULT_MAX_STEPS : maxSteps;
		contextTokenBudget = contextTokenBudget <= 0 || contextTokenBudget == OLD_DEFAULT_CONTEXT_TOKEN_BUDGET
				? DEFAULT_CONTEXT_TOKEN_BUDGET
				: contextTokenBudget;
		maxRetries = maxRetries < 0 ? DEFAULT_MAX_RETRIES : maxRetries;
		maxRetainedImages = maxRetainedImages < 0 ? DEFAULT_MAX_RETAINED_IMAGES : maxRetainedImages;
		permissions = normalizePermissions(permissions);
	}

	public static AnvilConfig defaults() {
		return new AnvilConfig(
				DEFAULT_PROVIDER,
				"",
				"",
				DEFAULT_MODEL,
				DEFAULT_MAX_STEPS,
				DEFAULT_CONTEXT_TOKEN_BUDGET,
				DEFAULT_MAX_RETRIES,
				DEFAULT_MAX_RETAINED_IMAGES,
				true,
				defaultPermissions()
		);
	}

	/** Switches provider type, base URL, and model. The API key and all other settings are kept. */
	public AnvilConfig withPreset(ProviderPreset preset) {
		return new AnvilConfig(
				preset.providerType(),
				preset.baseUrl(),
				apiKey,
				preset.defaultModel(),
				maxSteps,
				contextTokenBudget,
				maxRetries,
				maxRetainedImages,
				llmCompaction,
				permissions
		);
	}

	public ProviderConfig toProviderConfig() {
		return new ProviderConfig(provider, baseUrl, apiKey, model, ProviderConfig.DEFAULT_TIMEOUT_SECONDS);
	}

	public Map<PermissionKind, PermissionDecision> toPermissionMap() {
		Map<PermissionKind, PermissionDecision> map = new EnumMap<>(PermissionKind.class);
		for (PermissionKind kind : PermissionKind.values()) {
			String raw = permissions.getOrDefault(kind.name(), PermissionDecision.ASK.name())
					.trim()
					.toUpperCase(Locale.ROOT);
			try {
				map.put(kind, PermissionDecision.valueOf(raw));
			} catch (IllegalArgumentException e) {
				LOG.log(Level.WARNING, "Invalid permission decision '" + raw + "' for " + kind + "; defaulting to ASK");
				map.put(kind, PermissionDecision.ASK);
			}
		}
		return map;
	}

	public static AnvilConfig loadOrCreate(Path path) {
		Objects.requireNonNull(path, "path must not be null");
		try {
			if (Files.exists(path)) {
				String json = Files.readString(path, StandardCharsets.UTF_8);
				JsonElement parsed = JsonParser.parseString(json);
				if (parsed == null || !parsed.isJsonObject()) {
					return defaults();
				}
				JsonObject obj = parsed.getAsJsonObject();
				AnvilConfig loaded = fromJsonObject(obj);
				if (!obj.has(VERSION_KEY)) {
					upgradeFile(path, loaded);
				}
				return loaded;
			}
			AnvilConfig fresh = defaults();
			save(path, fresh);
			return fresh;
		} catch (IOException | JsonParseException e) {
			LOG.log(Level.WARNING, "Failed to load Anvil config from " + path + "; using defaults", e);
			return defaults();
		}
	}

	/** Rewrites an older file, so it shows what is in effect and later edits to it are honored. */
	private static void upgradeFile(Path path, AnvilConfig config) {
		try {
			save(path, config);
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to upgrade Anvil config " + path, e);
		}
	}

	static AnvilConfig fromJsonObject(JsonObject obj) {
		boolean current = obj.has(VERSION_KEY);
		String provider = optionalString(obj, "provider", DEFAULT_PROVIDER);
		String baseUrl = optionalString(obj, "baseUrl", "");
		String apiKey = optionalString(obj, "apiKey", "");
		String model = optionalString(obj, "model", DEFAULT_MODEL);
		int maxSteps = optionalInt(obj, "maxSteps", DEFAULT_MAX_STEPS);
		int contextTokenBudget = optionalInt(obj, "contextTokenBudget", DEFAULT_CONTEXT_TOKEN_BUDGET);
		int maxRetries = optionalInt(obj, "maxRetries", DEFAULT_MAX_RETRIES);
		int maxRetainedImages = optionalInt(obj, "maxRetainedImages", DEFAULT_MAX_RETAINED_IMAGES);
		boolean llmCompaction = !current || optionalBoolean(obj, "llmCompaction", true);
		if (!current && maxSteps == OLD_DEFAULT_MAX_STEPS) {
			maxSteps = DEFAULT_MAX_STEPS;
		}
		Map<String, String> permissions = null;
		if (obj.has("permissions") && obj.get("permissions").isJsonObject()) {
			permissions = new LinkedHashMap<>();
			for (Map.Entry<String, JsonElement> entry : obj.getAsJsonObject("permissions").entrySet()) {
				if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
					permissions.put(entry.getKey(), entry.getValue().getAsString());
				}
			}
		}
		return new AnvilConfig(
				provider,
				baseUrl,
				apiKey,
				model,
				maxSteps,
				contextTokenBudget,
				maxRetries,
				maxRetainedImages,
				llmCompaction,
				permissions
		);
	}

	private static String optionalString(JsonObject obj, String key, String fallback) {
		if (!obj.has(key) || obj.get(key).isJsonNull() || !obj.get(key).isJsonPrimitive()) {
			return fallback;
		}
		return obj.get(key).getAsString();
	}

	private static int optionalInt(JsonObject obj, String key, int fallback) {
		if (!obj.has(key) || obj.get(key).isJsonNull() || !obj.get(key).isJsonPrimitive()) {
			return fallback;
		}
		try {
			return obj.get(key).getAsInt();
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	private static boolean optionalBoolean(JsonObject obj, String key, boolean fallback) {
		if (!obj.has(key) || !obj.get(key).isJsonPrimitive()) {
			return fallback;
		}
		return obj.get(key).getAsBoolean();
	}

	public static void save(Path path, AnvilConfig config) throws IOException {
		Objects.requireNonNull(path, "path must not be null");
		Objects.requireNonNull(config, "config must not be null");
		Path parent = path.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		JsonObject json = GSON.toJsonTree(config).getAsJsonObject();
		json.addProperty(VERSION_KEY, VERSION);
		Files.writeString(path, GSON.toJson(json) + "\n", StandardCharsets.UTF_8);
	}

	private static Map<String, String> defaultPermissions() {
		Map<String, String> defaults = new LinkedHashMap<>();
		defaults.put(PermissionKind.READ.name(), PermissionDecision.ALLOW.name());
		defaults.put(PermissionKind.WORLD_ACTION.name(), PermissionDecision.ALLOW.name());
		defaults.put(PermissionKind.CHAT.name(), PermissionDecision.ASK.name());
		defaults.put(PermissionKind.COMMAND.name(), PermissionDecision.ASK.name());
		return Map.copyOf(defaults);
	}

	private static Map<String, String> normalizePermissions(Map<String, String> raw) {
		Map<String, String> merged = new LinkedHashMap<>(defaultPermissions());
		if (raw != null) {
			raw.forEach((key, value) -> {
				if (key != null && !key.isBlank() && value != null && !value.isBlank()) {
					merged.put(key.trim().toUpperCase(Locale.ROOT), value.trim().toUpperCase(Locale.ROOT));
				}
			});
		}
		return Map.copyOf(merged);
	}
}
