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
import dev.anvil.core.permission.PermissionRule;
import dev.anvil.core.provider.Effort;
import dev.anvil.core.provider.ModelEfforts;
import dev.anvil.core.provider.ModelLimits;
import dev.anvil.core.provider.ProviderConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
		List<PermissionRule> rules,
		String effort,
		Map<String, String> apiKeys,
		List<ChosenModel> recentModels,
		boolean showStatusHud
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
	private static final int MAX_RECENT_MODELS = 8;

	/**
	 * A model the player picked, with what its provider said about it, so a run after a restart uses the
	 * same numbers without asking again.
	 *
	 * @param endpoint {@link ProviderConfig#endpoint()} of the provider it was picked from
	 * @param contextWindow 0 if the provider did not say
	 * @param maxOutputTokens 0 if the provider did not say
	 * @param trainedContext 0 unless the model can hold more than the server runs it with
	 * @param efforts effort ids, or {@code null} if the provider did not say
	 */
	public record ChosenModel(
			String endpoint,
			String model,
			int contextWindow,
			int maxOutputTokens,
			int trainedContext,
			List<String> efforts
	) {
		public ChosenModel {
			efforts = efforts == null ? null : List.copyOf(efforts);
		}
	}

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
		rules = rules == null ? List.of() : List.copyOf(rules);
		effort = Effort.parse(effort).id();
		apiKeys = apiKeys == null ? Map.of() : Map.copyOf(apiKeys);
		recentModels = recentModels == null
				? List.of()
				: List.copyOf(recentModels.subList(0, Math.min(MAX_RECENT_MODELS, recentModels.size())));
	}

	/** Without a chosen effort, remembered keys, or recent models, and with the status HUD shown. */
	public AnvilConfig(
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
		this(provider, baseUrl, apiKey, model, maxSteps, contextTokenBudget, maxRetries, maxRetainedImages,
				llmCompaction, permissions, rules, null, null, null, true);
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
				defaultPermissions(),
				List.of()
		);
	}

	/** What the Model screen owns; every other setting is kept. */
	public AnvilConfig withModel(
			String provider,
			String baseUrl,
			String apiKey,
			String model,
			int contextTokenBudget,
			String effort,
			Map<String, String> apiKeys,
			List<ChosenModel> recentModels
	) {
		return new AnvilConfig(provider, baseUrl, apiKey, model, maxSteps, contextTokenBudget, maxRetries,
				maxRetainedImages, llmCompaction, permissions, rules, effort, apiKeys, recentModels, showStatusHud);
	}

	/** What the Settings screen owns; the model and how to reach it are kept. */
	public AnvilConfig withGeneral(
			int maxSteps,
			int maxRetries,
			int maxRetainedImages,
			boolean llmCompaction,
			Map<String, String> permissions,
			List<PermissionRule> rules
	) {
		return new AnvilConfig(provider, baseUrl, apiKey, model, maxSteps, contextTokenBudget, maxRetries,
				maxRetainedImages, llmCompaction, permissions, rules, effort, apiKeys, recentModels, showStatusHud);
	}

	public AnvilConfig withStatusHud(boolean showStatusHud) {
		return new AnvilConfig(provider, baseUrl, apiKey, model, maxSteps, contextTokenBudget, maxRetries,
				maxRetainedImages, llmCompaction, permissions, rules, effort, apiKeys, recentModels, showStatusHud);
	}

	/** Appends rules, moving repeats to the end so they take effect as the newest. */
	public AnvilConfig withRules(List<PermissionRule> added) {
		List<PermissionRule> next = new ArrayList<>(rules);
		next.removeAll(added);
		next.addAll(added);
		return withGeneral(maxSteps, maxRetries, maxRetainedImages, llmCompaction, permissions, next);
	}

	/** The saved details of the current model, or {@code null} if it was not picked on the Model screen. */
	public ChosenModel chosenModel() {
		String endpoint = toEndpoint().endpoint();
		return recentModels.stream()
				.filter(chosen -> chosen.model().equals(model) && chosen.endpoint().equals(endpoint))
				.findFirst()
				.orElse(null);
	}

	public ModelLimits modelLimits() {
		ChosenModel chosen = chosenModel();
		return ModelLimits.resolve(
				toEndpoint().type(),
				model,
				chosen == null ? 0 : chosen.contextWindow(),
				chosen == null ? 0 : chosen.maxOutputTokens());
	}

	/** The effort to send: the saved one, moved to a level the model has. */
	public Effort effectiveEffort() {
		ChosenModel chosen = chosenModel();
		List<Effort> supported = chosen == null || chosen.efforts() == null
				? ModelEfforts.known(toEndpoint().type(), model)
				: chosen.efforts().stream().map(Effort::parse).toList();
		return Effort.clamp(Effort.parse(effort), supported);
	}

	public ProviderConfig toProviderConfig() {
		return new ProviderConfig(
				provider, baseUrl, apiKey, model, ProviderConfig.DEFAULT_TIMEOUT_SECONDS, effectiveEffort());
	}

	private ProviderConfig toEndpoint() {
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

	/** @param setAside where an unreadable file was moved, or {@code null} */
	public record Loaded(AnvilConfig config, Path setAside) {}

	public static AnvilConfig loadOrCreate(Path path) {
		return load(path).config();
	}

	/**
	 * Reads the config, creating it if missing. A file that cannot be read is moved aside, so saving the
	 * defaults that stand in for it cannot destroy the player's settings and keys.
	 */
	public static Loaded load(Path path) {
		Objects.requireNonNull(path, "path must not be null");
		try {
			if (!Files.exists(path)) {
				AnvilConfig fresh = defaults();
				save(path, fresh);
				return new Loaded(fresh, null);
			}
			JsonElement parsed = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8));
			if (!parsed.isJsonObject()) {
				throw new JsonParseException("Not a JSON object");
			}
			JsonObject obj = parsed.getAsJsonObject();
			AnvilConfig loaded = fromJsonObject(obj);
			if (!obj.has(VERSION_KEY) || !obj.has("rules")) {
				upgradeFile(path, loaded);
			}
			return new Loaded(loaded, null);
		} catch (IOException | RuntimeException e) {
			// The parser's message can quote the file, and with it a key, so only the kind of error is logged.
			LOG.log(Level.WARNING, "Failed to load Anvil config from " + path + " (" + e.getClass().getSimpleName()
					+ "); using defaults");
			return new Loaded(defaults(), setAside(path));
		}
	}

	private static Path setAside(Path path) {
		if (!Files.exists(path)) {
			return null;
		}
		Path target = path.resolveSibling(path.getFileName() + ".bad");
		for (int i = 2; Files.exists(target); i++) {
			target = path.resolveSibling(path.getFileName() + ".bad" + i);
		}
		try {
			return Files.move(path, target);
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to move unreadable Anvil config aside", e);
			return null;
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
				parseRules(obj),
				optionalString(obj, "effort", null),
				parseKeys(obj),
				parseRecentModels(obj),
				optionalBoolean(obj, "showStatusHud", true)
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

	private static Map<String, String> parseKeys(JsonObject obj) {
		Map<String, String> keys = new LinkedHashMap<>();
		if (obj.has("apiKeys") && obj.get("apiKeys").isJsonObject()) {
			obj.getAsJsonObject("apiKeys").entrySet().forEach(entry -> {
				if (entry.getValue().isJsonPrimitive()) {
					keys.put(entry.getKey(), entry.getValue().getAsString());
				}
			});
		}
		return keys;
	}

	private static List<ChosenModel> parseRecentModels(JsonObject obj) {
		List<ChosenModel> models = new ArrayList<>();
		if (!obj.has("recentModels") || !obj.get("recentModels").isJsonArray()) {
			return models;
		}
		for (JsonElement element : obj.getAsJsonArray("recentModels")) {
			try {
				ChosenModel chosen = GSON.fromJson(element, ChosenModel.class);
				if (chosen != null && chosen.endpoint() != null && chosen.model() != null) {
					models.add(chosen);
				}
			} catch (RuntimeException e) {
				LOG.log(Level.WARNING, "Ignoring unreadable recent model", e);
			}
		}
		return models;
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
		// Through a temporary file, so a crash cannot leave half a config behind.
		Path temp = Files.createTempFile(parent != null ? parent : Path.of("."), "anvil-", ".tmp");
		try {
			Files.writeString(temp, GSON.toJson(json) + "\n", StandardCharsets.UTF_8);
			try {
				Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(temp);
		}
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
