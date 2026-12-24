package dev.anvil.mod.ui;

import dev.anvil.core.provider.Effort;
import dev.anvil.core.provider.ModelEfforts;
import dev.anvil.core.provider.ModelInfo;
import dev.anvil.core.provider.ModelLimits;
import dev.anvil.core.provider.ProviderConfig;
import dev.anvil.core.provider.ProviderPreset;
import dev.anvil.mod.config.AnvilConfig;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * What the Model screen is editing, with no Minecraft dependencies. Nothing is saved until
 * {@link #applyTo}.
 *
 * <p>API keys are held per {@link ProviderConfig#endpoint()}, so changing provider or address shows that
 * address's key or none, and a key is never sent anywhere it was not entered for.
 *
 * <p>Effort and context size keep what the player asked for and derive what the model allows, so
 * browsing past a smaller model does not lose the choice.
 */
public final class ModelDraft {

	/** Model lists should answer quickly; this is per page. */
	private static final int LIST_TIMEOUT_SECONDS = 20;
	/** The largest size offered when a model's window is unknown. */
	private static final int UNKNOWN_CEILING = 200_000;
	private static final int[] CONTEXT_STEPS = {
			16_000, 32_000, 64_000, 128_000, 200_000, 400_000, 600_000, 800_000, 1_000_000};
	private static final String CUSTOM = "openai-compatible";

	private final Map<String, String> keys;
	private final List<AnvilConfig.ChosenModel> recents;
	private String type;
	private String baseUrl;
	private String model;
	private Effort wantedEffort;
	private int wantedContext;
	/** What is known about {@link #model} from its provider. */
	private AnvilConfig.ChosenModel details;
	/** The current model's list entry, when the list has loaded. */
	private ModelInfo listed;

	public ModelDraft(AnvilConfig config) {
		this.type = config.provider().toLowerCase(Locale.ROOT);
		this.baseUrl = config.baseUrl();
		this.model = config.model();
		this.wantedEffort = Effort.parse(config.effort());
		this.wantedContext = config.contextTokenBudget();
		this.keys = new LinkedHashMap<>(config.apiKeys());
		this.recents = new ArrayList<>(config.recentModels());
		// A config from before keys were kept per address: its one key belongs to the current one.
		if (!config.apiKey().isEmpty()) {
			setApiKey(config.apiKey());
		}
		this.details = saved(model);
	}

	public String providerName() {
		return ProviderPreset.detect(type, baseUrl).map(ProviderPreset::displayName).orElse("Custom");
	}

	public String baseUrl() {
		return baseUrl;
	}

	public String model() {
		return model;
	}

	public ModelInfo listed() {
		return listed;
	}

	public String endpoint() {
		return new ProviderConfig(type, baseUrl, "", "", 0).endpoint();
	}

	public String apiKey() {
		return keys.getOrDefault(endpoint(), "");
	}

	public void setApiKey(String key) {
		if (key == null || key.isBlank()) {
			keys.remove(endpoint());
		} else {
			keys.put(endpoint(), key.strip());
		}
	}

	/** How to reach the provider being edited, for its model list. */
	public ProviderConfig connection() {
		return new ProviderConfig(type, baseUrl, apiKey(), model, LIST_TIMEOUT_SECONDS);
	}

	/** Moves to the next preset, then the custom server, with the model last used there. */
	public void nextProvider() {
		ProviderPreset[] presets = ProviderPreset.values();
		int next = ProviderPreset.detect(type, baseUrl).map(preset -> preset.ordinal() + 1).orElse(0);
		if (next < presets.length) {
			useProvider(presets[next].providerType(), presets[next].baseUrl(), presets[next].defaultModel());
			return;
		}
		String url = recents.stream()
				.filter(recent -> recent.endpoint().startsWith(CUSTOM + "|"))
				.map(recent -> recent.endpoint().substring(CUSTOM.length() + 1))
				.findFirst()
				.orElse("");
		useProvider(CUSTOM, url, "");
	}

	private void useProvider(String type, String baseUrl, String fallbackModel) {
		this.type = type;
		this.baseUrl = baseUrl;
		List<String> used = recentIds();
		select(used.isEmpty() ? fallbackModel : used.getFirst(), null);
	}

	public void setBaseUrl(String url) {
		baseUrl = url.strip();
		listed = null;
		details = saved(model);
	}

	/** @param info the list entry picked, or {@code null} for a typed or remembered ID */
	public void select(String id, ModelInfo info) {
		model = id.strip();
		listed = info;
		details = info == null ? saved(model) : from(info);
	}

	/** Takes the provider's current word on the selected model once its list has loaded. */
	public void catalog(List<ModelInfo> models) {
		models.stream()
				.filter(info -> info.id().equals(model))
				.findFirst()
				.ifPresent(info -> select(model, info));
	}

	public List<String> recentIds() {
		String endpoint = endpoint();
		return recents.stream()
				.filter(recent -> recent.endpoint().equals(endpoint))
				.map(AnvilConfig.ChosenModel::model)
				.toList();
	}

	public ModelLimits limits() {
		return ModelLimits.resolve(type, model, details.contextWindow(), details.maxOutputTokens());
	}

	public boolean windowKnown() {
		return details.contextWindow() > 0 || !ModelLimits.of(type, model).equals(ModelLimits.UNKNOWN);
	}

	/** The levels the model has, or {@code null} if nobody has said. */
	public List<Effort> efforts() {
		return details.efforts() == null
				? ModelEfforts.known(type, model)
				: details.efforts().stream().map(Effort::parse).toList();
	}

	public Effort effort() {
		return Effort.clamp(wantedEffort, efforts());
	}

	public boolean effortAdjustable() {
		List<Effort> efforts = efforts();
		return efforts != null && !efforts.isEmpty();
	}

	public void cycleEffort() {
		List<Effort> choices = new ArrayList<>();
		choices.add(Effort.DEFAULT);
		if (effortAdjustable()) {
			choices.addAll(efforts());
		}
		wantedEffort = choices.get((choices.indexOf(effort()) + 1) % choices.size());
	}

	/** Zero is automatic. A size too large for the model is lowered to what fits. */
	public int context() {
		boolean bounded = windowKnown() || details.trainedContext() > 0;
		return wantedContext > 0 && bounded ? Math.min(wantedContext, ceiling()) : wantedContext;
	}

	/** The model's window less room for the reply. */
	private int ceiling() {
		int output = limits().requestOutputTokens();
		if (windowKnown()) {
			return limits().contextWindow() - output;
		}
		int trained = details.trainedContext();
		return trained > 0 ? Math.max(trained / 2, trained - output) : UNKNOWN_CEILING;
	}

	/** Automatic, then round sizes up to the ceiling. */
	List<Integer> contextChoices() {
		int ceiling = ceiling();
		TreeSet<Integer> choices = new TreeSet<>();
		choices.add(0);
		for (int step : CONTEXT_STEPS) {
			if (step < ceiling) {
				choices.add(step);
			}
		}
		choices.add(ceiling);
		choices.add(context());
		return List.copyOf(choices);
	}

	public void stepContext(int direction) {
		List<Integer> choices = contextChoices();
		int next = Math.clamp(choices.indexOf(context()) + direction, 0, choices.size() - 1);
		wantedContext = choices.get(next);
	}

	/** For example {@code Automatic: 200K of 1M}. */
	public String contextLabel() {
		String size = context() == 0 ? "Automatic: " + tokens(limits().contextBudget(0)) : tokens(context());
		return size + (windowKnown() ? " of " + tokens(limits().contextWindow()) : " (window unknown)");
	}

	/** What was changed to fit the model, or empty. */
	public String adjustment() {
		if (effort() != wantedEffort) {
			return "No " + wantedEffort.label() + " effort on this model; using " + effort().label() + ".";
		}
		if (context() != wantedContext) {
			return "Context lowered to " + tokens(context()) + ", the most this model fits.";
		}
		return "";
	}

	/** Why the model list cannot be fetched yet, or {@code null} if it can. */
	public String listProblem() {
		if (CUSTOM.equals(type) && baseUrl.isBlank()) {
			return "Enter the server's base URL.";
		}
		if (connection().requiresApiKey() && apiKey().isEmpty()) {
			return "Enter the API key for " + providerName() + " to list models.";
		}
		return null;
	}

	/** Why this cannot be saved, or {@code null}. A missing key can be added later. */
	public String saveProblem() {
		if (CUSTOM.equals(type) && baseUrl.isBlank()) {
			return "Enter the server's base URL.";
		}
		return model.isEmpty() ? "Pick a model, or type its ID and press Enter." : null;
	}

	public AnvilConfig applyTo(AnvilConfig base) {
		List<AnvilConfig.ChosenModel> next = new ArrayList<>(recents);
		next.removeIf(recent -> recent.model().equals(model) && recent.endpoint().equals(endpoint()));
		next.addFirst(details);
		return base.withModel(type, baseUrl, apiKey(), model, context(), effort().id(), keys, next);
	}

	public static String tokens(int count) {
		if (count >= 1_000_000) {
			int tenths = count / 100_000;
			return tenths % 10 == 0 ? tenths / 10 + "M" : tenths / 10 + "." + tenths % 10 + "M";
		}
		return count >= 1_000 ? count / 1_000 + "K" : String.valueOf(count);
	}

	private AnvilConfig.ChosenModel saved(String id) {
		String endpoint = endpoint();
		return recents.stream()
				.filter(recent -> recent.model().equals(id) && recent.endpoint().equals(endpoint))
				.findFirst()
				.orElseGet(() -> new AnvilConfig.ChosenModel(endpoint, id, 0, 0, 0, null));
	}

	private AnvilConfig.ChosenModel from(ModelInfo info) {
		return new AnvilConfig.ChosenModel(
				endpoint(),
				info.id(),
				info.contextWindow(),
				info.maxOutputTokens(),
				info.trainedContext(),
				info.efforts() == null ? null : info.efforts().stream().map(Effort::id).toList());
	}
}
