package dev.anvil.mod.ui;

import dev.anvil.core.permission.PermissionDecision;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.provider.ProviderConfig;
import dev.anvil.core.provider.ProviderPreset;
import dev.anvil.mod.bridge.AnvilRuntime;
import dev.anvil.mod.config.AnvilConfig;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * In-game settings screen for Anvil so players can configure providers, API keys,
 * retry/image limits, and permission tiers without editing {@code anvil.json} by hand.
 */
public final class AnvilSettingsScreen extends Screen {

	private static final List<String> PROVIDERS = List.of(
			"gemini", "openai", "anthropic", "openrouter", "groq", "ollama", "openai-compatible"
	);
	private static final int COLOR_BG = 0xCC121417;
	private static final int COLOR_TEXT = 0xFFFFFFFF;
	private static final int COLOR_MUTED = 0xFF9AA5B4;
	private static final int COLOR_ERROR = 0xFFF87171;

	private final AnvilRuntime runtime;
	private final Screen parent;
	private final Map<PermissionKind, PermissionDecision> permissions = new EnumMap<>(PermissionKind.class);

	private int providerIndex;
	private boolean revealApiKey = false;
	private String rawApiKey;
	private String draftModel;
	private String draftBaseUrl;
	private String draftMaxSteps;
	private String draftMaxRetries;
	private String draftMaxImages;
	private boolean llmCompaction;
	private boolean forgetRules;
	private String feedback = "";
	private int feedbackColor = COLOR_ERROR;

	private EditBox modelBox;
	private EditBox baseUrlBox;
	private EditBox apiKeyBox;
	private EditBox maxStepsBox;
	private EditBox maxRetriesBox;
	private EditBox maxImagesBox;
	private Button providerButton;
	private Button presetButton;
	private Button revealButton;

	public AnvilSettingsScreen(AnvilRuntime runtime, Screen parent) {
		super(Minecraft.getInstance(), Minecraft.getInstance().font, Component.literal("Anvil Settings"));
		this.runtime = runtime;
		this.parent = parent;
		AnvilConfig cfg = runtime.currentConfig();
		this.providerIndex = Math.max(0, PROVIDERS.indexOf(cfg.provider().toLowerCase(Locale.ROOT)));
		this.rawApiKey = cfg.apiKey();
		this.draftModel = cfg.model();
		this.draftBaseUrl = cfg.baseUrl();
		this.draftMaxSteps = String.valueOf(cfg.maxSteps());
		this.draftMaxRetries = String.valueOf(cfg.maxRetries());
		this.draftMaxImages = String.valueOf(cfg.maxRetainedImages());
		this.llmCompaction = cfg.llmCompaction();
		this.permissions.putAll(cfg.toPermissionMap());
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	protected void init() {
		if (this.modelBox != null) {
			captureDraftFields();
		}
		int formW = Math.min(360, this.width - 40);
		int x = (this.width - formW) / 2;
		int labelW = 104;
		int fieldX = x + labelW;
		int fieldW = formW - labelW;
		int y = 24;

		int providerW = (fieldW - 4) / 2;
		this.providerButton = addRenderableWidget(
				Button.builder(Component.literal(PROVIDERS.get(providerIndex)), b -> cycleProvider())
						.bounds(fieldX, y, providerW, 18).build()
		);
		this.presetButton = addRenderableWidget(
				Button.builder(Component.literal("Preset"), b -> applyNextPreset())
						.bounds(fieldX + providerW + 4, y, fieldW - providerW - 4, 18).build()
		);
		y += 24;

		this.modelBox = addBox(fieldX, y, fieldW, draftModel, "Model ID (e.g. gemini-3.8-flash)");
		y += 22;

		this.baseUrlBox = addBox(fieldX, y, fieldW, draftBaseUrl, "Optional custom base URL");
		y += 22;

		this.apiKeyBox = new EditBox(this.font, fieldX, y, fieldW - 46, 18, Component.literal("API Key"));
		this.apiKeyBox.setMaxLength(512);
		boolean editableKey = revealApiKey || rawApiKey.isEmpty();
		this.apiKeyBox.setValue(editableKey ? rawApiKey : maskKey(rawApiKey));
		this.apiKeyBox.setEditable(editableKey);
		addRenderableWidget(this.apiKeyBox);
		this.baseUrlBox.setResponder(value -> onBaseUrlChanged());
		refreshProviderHints();
		this.revealButton = addRenderableWidget(
				Button.builder(Component.literal(revealApiKey ? "Hide" : "Show"), b -> toggleReveal())
						.bounds(fieldX + fieldW - 42, y, 42, 18).build()
		);
		y += 26;

		int smallW = 54;
		this.maxStepsBox = addBox(fieldX, y, smallW, draftMaxSteps, "Steps");
		this.maxRetriesBox = addBox(fieldX + 60, y, smallW, draftMaxRetries, "Retries");
		this.maxImagesBox = addBox(fieldX + 120, y, smallW, draftMaxImages, "Images");
		y += 28;

		// Permission category toggles (2x2 grid).
		PermissionKind[] kinds = PermissionKind.values();
		int cellW = (formW - 8) / 2;
		for (int i = 0; i < kinds.length; i++) {
			PermissionKind kind = kinds[i];
			int col = i % 2;
			int row = i / 2;
			int bx = x + col * (cellW + 8);
			int by = y + row * 22;
			addRenderableWidget(Button.builder(Component.literal(permissionLabel(kind)), b -> {
				PermissionDecision next = cycle(permissions.getOrDefault(kind, PermissionDecision.ASK));
				permissions.put(kind, next);
				b.setMessage(Component.literal(permissionLabel(kind)));
			}).bounds(bx, by, cellW, 18).build());
		}
		y += 52;

		// Only ALLOW rules are what "Always" adds; hand-written DENY and ASK rules are left alone.
		long remembered = runtime.currentConfig().rules().stream()
				.filter(rule -> rule.decision() == PermissionDecision.ALLOW)
				.count();
		if (remembered > 0 && !forgetRules) {
			addRenderableWidget(Button.builder(Component.literal("Forget Always (" + remembered + ")"), b -> {
				forgetRules = true;
				b.active = false;
				b.setMessage(Component.literal("Save to apply"));
			}).bounds(x + formW - 100, 3, 100, 16).build());
		}

		addRenderableWidget(Button.builder(Component.literal("Save & Reload"), b -> saveAndClose())
				.bounds(x, y, 110, 20).build());
		addRenderableWidget(Button.builder(Component.literal("Back"), b -> closeToParent())
				.bounds(x + 116, y, 64, 20).build());
		addRenderableWidget(Button.builder(Component.literal(compactionLabel()), b -> {
			llmCompaction = !llmCompaction;
			b.setMessage(Component.literal(compactionLabel()));
		}).bounds(x + 186, y, formW - 186, 20).build());
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		graphics.fill(0, 0, this.width, this.height, COLOR_BG);
		int formW = Math.min(360, this.width - 40);
		int x = (this.width - formW) / 2;

		graphics.centeredText(this.font, "Anvil Settings", this.width / 2, 8, COLOR_TEXT);
		graphics.text(this.font, "Provider", x, 29, COLOR_MUTED, false);
		graphics.text(this.font, "Model", x, 53, COLOR_MUTED, false);
		graphics.text(this.font, "Base URL", x, 75, COLOR_MUTED, false);
		graphics.text(this.font, keyRequired() ? "API Key" : "API Key (opt.)", x, 97, COLOR_MUTED, false);
		graphics.text(this.font, "Steps / Retry / Img", x, 123, COLOR_MUTED, false);

		if (!feedback.isEmpty()) {
			graphics.centeredText(this.font, feedback, this.width / 2, 224, feedbackColor);
		}
		super.extractRenderState(graphics);
	}

	private void cycleProvider() {
		providerIndex = (providerIndex + 1) % PROVIDERS.size();
		String type = PROVIDERS.get(providerIndex);
		providerButton.setMessage(Component.literal(type));
		baseUrlBox.setValue(ProviderPreset.baseUrlForProviderType(type, baseUrlBox.getValue()));
		feedback = "";
		refreshProviderHints();
	}

	/** Fills provider, model, and base URL from the next preset. The API key field is left alone. */
	private void applyNextPreset() {
		ProviderPreset preset = currentPreset().map(ProviderPreset::next).orElse(ProviderPreset.values()[0]);
		AnvilConfig applied = runtime.currentConfig().withPreset(preset);
		providerIndex = PROVIDERS.indexOf(applied.provider());
		providerButton.setMessage(Component.literal(applied.provider()));
		modelBox.setValue(applied.model());
		baseUrlBox.setValue(applied.baseUrl());
		feedback = preset.requiresApiKey()
				? "Check the API key is for " + preset.displayName()
				: "No API key needed for " + preset.displayName();
		feedbackColor = COLOR_MUTED;
		refreshProviderHints();
	}

	/** A preset's API key note no longer applies once the endpoint changes. Save errors stay. */
	private void onBaseUrlChanged() {
		if (feedbackColor == COLOR_MUTED) {
			feedback = "";
		}
		refreshProviderHints();
	}

	private Optional<ProviderPreset> currentPreset() {
		return ProviderPreset.detect(PROVIDERS.get(providerIndex), baseUrlBox.getValue());
	}

	private boolean keyRequired() {
		String url = baseUrlBox == null ? draftBaseUrl : baseUrlBox.getValue();
		return new ProviderConfig(PROVIDERS.get(providerIndex), url, "", "", 0).requiresApiKey();
	}

	private void refreshProviderHints() {
		String name = currentPreset().map(ProviderPreset::displayName).orElse("Custom");
		String label = "Preset: " + name;
		boolean fits = this.font.width(label) <= presetButton.getWidth() - 8;
		presetButton.setMessage(Component.literal(fits ? label : name));
		apiKeyBox.setHint(Component.literal(apiKeyHint()));
	}

	private String apiKeyHint() {
		if (ProviderPreset.OLLAMA.providerType().equals(PROVIDERS.get(providerIndex))) {
			return "No API key needed";
		}
		return keyRequired() ? "API key" : "API key (optional)";
	}

	private void captureDraftFields() {
		if (modelBox != null) {
			draftModel = modelBox.getValue();
		}
		if (baseUrlBox != null) {
			draftBaseUrl = baseUrlBox.getValue();
		}
		if (apiKeyBox != null && (revealApiKey || rawApiKey.isEmpty())) {
			rawApiKey = apiKeyBox.getValue().trim();
		}
		if (maxStepsBox != null) {
			draftMaxSteps = maxStepsBox.getValue();
		}
		if (maxRetriesBox != null) {
			draftMaxRetries = maxRetriesBox.getValue();
		}
		if (maxImagesBox != null) {
			draftMaxImages = maxImagesBox.getValue();
		}
	}

	private void toggleReveal() {
		if (revealApiKey || rawApiKey.isEmpty()) {
			rawApiKey = apiKeyBox.getValue().trim();
		}
		revealApiKey = !revealApiKey;
		boolean editableKey = revealApiKey || rawApiKey.isEmpty();
		apiKeyBox.setValue(editableKey ? rawApiKey : maskKey(rawApiKey));
		apiKeyBox.setEditable(editableKey);
		revealButton.setMessage(Component.literal(revealApiKey ? "Hide" : "Show"));
	}

	private void saveAndClose() {
		captureDraftFields();
		String keyToSave = rawApiKey;

		int steps = parsePositive(draftMaxSteps, AnvilConfig.DEFAULT_MAX_STEPS);
		int retries = parseNonNegative(draftMaxRetries, AnvilConfig.DEFAULT_MAX_RETRIES);
		int images = parseNonNegative(draftMaxImages, AnvilConfig.DEFAULT_MAX_RETAINED_IMAGES);

		Map<String, String> permsMap = new LinkedHashMap<>();
		for (PermissionKind kind : PermissionKind.values()) {
			permsMap.put(kind.name(), permissions.getOrDefault(kind, PermissionDecision.ASK).name());
		}

		AnvilConfig updated = new AnvilConfig(
				PROVIDERS.get(providerIndex),
				draftBaseUrl.trim(),
				keyToSave,
				draftModel.trim(),
				steps,
				runtime.currentConfig().contextTokenBudget(),
				retries,
				images,
				llmCompaction,
				permsMap,
				runtime.currentConfig().rules().stream()
						.filter(rule -> !forgetRules || rule.decision() != PermissionDecision.ALLOW)
						.toList()
		);
		String error = runtime.saveConfigAndReload(updated);
		if (error == null) {
			closeToParent();
		} else {
			feedback = error;
			feedbackColor = COLOR_ERROR;
		}
	}

	private void closeToParent() {
		Minecraft.getInstance().gui.setScreen(parent);
	}

	private EditBox addBox(int x, int y, int width, String value, String hint) {
		EditBox box = new EditBox(this.font, x, y, width, 18, Component.literal(hint));
		box.setMaxLength(256);
		box.setValue(value == null ? "" : value);
		box.setHint(Component.literal(hint));
		addRenderableWidget(box);
		return box;
	}

	private String compactionLabel() {
		return "Summaries: " + (llmCompaction ? "ON" : "OFF");
	}

	private String permissionLabel(PermissionKind kind) {
		PermissionDecision d = permissions.getOrDefault(kind, PermissionDecision.ASK);
		return kind.name() + ": " + d.name();
	}

	private static PermissionDecision cycle(PermissionDecision current) {
		return switch (current) {
			case ALLOW -> PermissionDecision.ASK;
			case ASK -> PermissionDecision.DENY;
			case DENY -> PermissionDecision.ALLOW;
		};
	}

	private static String maskKey(String key) {
		if (key == null || key.isEmpty()) {
			return "";
		}
		int keep = Math.min(4, key.length());
		return "••••••" + key.substring(key.length() - keep);
	}

	private static int parsePositive(String raw, int fallback) {
		try {
			int v = Integer.parseInt(raw.trim());
			return v > 0 ? v : fallback;
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	private static int parseNonNegative(String raw, int fallback) {
		try {
			int v = Integer.parseInt(raw.trim());
			return v >= 0 ? v : fallback;
		} catch (NumberFormatException e) {
			return fallback;
		}
	}
}
