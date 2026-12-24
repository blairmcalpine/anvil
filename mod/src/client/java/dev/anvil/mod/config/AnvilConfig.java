package dev.anvil.mod.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import dev.anvil.core.agent.RetryPolicy;
import dev.anvil.core.permission.PermissionDecision;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.permission.PermissionRule;
import dev.anvil.core.provider.ProviderConfig;
import dev.anvil.core.provider.ProviderPreset;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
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
		Map<String, String> permissions,
		List<PermissionRule> rules
) {
	private static final Logger LOG = Logger.getLogger(AnvilConfig.class.getName());
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	public static final String DEFAULT_PROVIDER = "openai";
	public static final String DEFAULT_MODEL = "gpt-4.1";
	public static final int DEFAULT_MAX_STEPS = 20;
	public static final int DEFAULT_CONTEXT_TOKEN_BUDGET = 32_000;
	public static final int DEFAULT_MAX_RETRIES = RetryPolicy.DEFAULT_MAX_ATTEMPTS;
	public static final int DEFAULT_MAX_RETAINED_IMAGES = 2;

	public AnvilConfig {
		provider = provider == null || provider.isBlank() ? DEFAULT_PROVIDER : provider.trim();
		baseUrl = baseUrl == null ? "" : baseUrl.trim();
		apiKey = apiKey == null ? "" : apiKey.trim();
		model = model == null || model.isBlank() ? DEFAULT_MODEL : model.trim();
		maxSteps = maxSteps <= 0 ? DEFAULT_MAX_STEPS : maxSteps;
		contextTokenBudget = contextTokenBudget <= 0 ? DEFAULT_CONTEXT_TOKEN_BUDGET : contextTokenBudget;
		maxRetries = maxRetries < 0 ? DEFAULT_MAX_RETRIES : maxRetries;
		maxRetainedImages = maxRetainedImages < 0 ? DEFAULT_MAX_RETAINED_IMAGES : maxRetainedImages;
		permissions = normalizePermissions(permissions);
		rules = rules == null ? List.of() : List.copyOf(rules);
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
				false,
				defaultPermissions(),
				List.of()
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
				permissions,
				rules
		);
	}

	/** Appends rules, moving repeats to the end so they take effect as the newest. */
	public AnvilConfig withRules(List<PermissionRule> added) {
		List<PermissionRule> next = new ArrayList<>(rules);
		next.removeAll(added);
		next.addAll(added);
		return new AnvilConfig(provider, baseUrl, apiKey, model, maxSteps, contextTokenBudget, maxRetries,
				maxRetainedImages, llmCompaction, permissions, next);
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
				AnvilConfig loaded = fromJsonObject(parsed.getAsJsonObject());
				if (!parsed.getAsJsonObject().has("rules")) {
					saveMigrated(path, loaded);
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

	/** Written back so a later hand edit is not migrated again. A failure must not discard the settings. */
	private static void saveMigrated(Path path, AnvilConfig config) {
		try {
			save(path, config);
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to save migrated Anvil config to " + path, e);
		}
	}

	static AnvilConfig fromJsonObject(JsonObject obj) {
		String provider = optionalString(obj, "provider", DEFAULT_PROVIDER);
		String baseUrl = optionalString(obj, "baseUrl", "");
		String apiKey = optionalString(obj, "apiKey", "");
		String model = optionalString(obj, "model", DEFAULT_MODEL);
		int maxSteps = optionalInt(obj, "maxSteps", DEFAULT_MAX_STEPS);
		int contextTokenBudget = optionalInt(obj, "contextTokenBudget", DEFAULT_CONTEXT_TOKEN_BUDGET);
		int maxRetries = optionalInt(obj, "maxRetries", DEFAULT_MAX_RETRIES);
		int maxRetainedImages = optionalInt(obj, "maxRetainedImages", DEFAULT_MAX_RETAINED_IMAGES);
		boolean llmCompaction = optionalBoolean(obj, "llmCompaction", false);
		Map<String, String> permissions = null;
		if (obj.has("permissions") && obj.get("permissions").isJsonObject()) {
			permissions = new LinkedHashMap<>();
			for (Map.Entry<String, JsonElement> entry : obj.getAsJsonObject("permissions").entrySet()) {
				if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
					permissions.put(entry.getKey(), entry.getValue().getAsString());
				}
			}
		}
		// Only configs written since rules existed have the key, and only those mean WORLD_ACTION for builds.
		if (!obj.has("rules")) {
			permissions = migrateBuildPermission(permissions);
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
				permissions,
				parseRules(obj)
		);
	}

	/**
	 * Builds used to be gated by COMMAND, while WORLD_ACTION (default ALLOW) gated nothing. Taking the
	 * stricter of the two keeps every prompt and DENY the player had.
	 */
	private static Map<String, String> migrateBuildPermission(Map<String, String> saved) {
		Map<String, String> next = new LinkedHashMap<>();
		if (saved != null) {
			saved.forEach((key, value) -> next.put(key.trim().toUpperCase(Locale.ROOT), value));
		}
		PermissionDecision world = decision(next.get(PermissionKind.WORLD_ACTION.name()), PermissionDecision.ALLOW);
		PermissionDecision command = decision(next.get(PermissionKind.COMMAND.name()), PermissionDecision.ASK);
		// Declared from most to least permissive: ALLOW, ASK, DENY.
		PermissionDecision stricter = world.compareTo(command) >= 0 ? world : command;
		next.put(PermissionKind.WORLD_ACTION.name(), stricter.name());
		return next;
	}

	/** Blank means unset. Anything unreadable asks, as {@link #toPermissionMap} does. */
	private static PermissionDecision decision(String raw, PermissionDecision unset) {
		if (raw == null || raw.isBlank()) {
			return unset;
		}
		try {
			return PermissionDecision.valueOf(raw.trim().toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException e) {
			return PermissionDecision.ASK;
		}
	}

	private static List<PermissionRule> parseRules(JsonObject obj) {
		List<PermissionRule> rules = new ArrayList<>();
		if (!obj.has("rules") || !obj.get("rules").isJsonArray()) {
			return rules;
		}
		for (JsonElement element : obj.getAsJsonArray("rules")) {
			try {
				JsonObject rule = element.getAsJsonObject();
				String raw = rule.get("decision").getAsString().trim().toUpperCase(Locale.ROOT);
				rules.add(new PermissionRule(
						rule.get("tool").getAsString().trim(),
						rule.get("pattern").getAsString().trim(),
						decision(raw, PermissionDecision.ASK)));
			} catch (RuntimeException e) {
				LOG.log(Level.WARNING, "Ignoring unreadable permission rule: " + element, e);
			}
		}
		return rules;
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
		Files.writeString(path, GSON.toJson(config) + "\n", StandardCharsets.UTF_8);
	}

	private static Map<String, String> defaultPermissions() {
		Map<String, String> defaults = new LinkedHashMap<>();
		defaults.put(PermissionKind.READ.name(), PermissionDecision.ALLOW.name());
		defaults.put(PermissionKind.WORLD_ACTION.name(), PermissionDecision.ASK.name());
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
