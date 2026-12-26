package dev.anvil.mod.ui;

import dev.anvil.core.permission.PermissionDecision;
import dev.anvil.core.permission.PermissionKind;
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
import java.util.Map;

/**
 * In-game settings screen for Anvil so players can configure retry/image limits and permission tiers
 * without editing {@code anvil.json} by hand. The provider and model are on {@link ModelScreen}.
 */
public final class AnvilSettingsScreen extends Screen {

	private static final int COLOR_BG = 0xCC121417;
	private static final int COLOR_TEXT = 0xFFFFFFFF;
	private static final int COLOR_MUTED = 0xFF9AA5B4;
	private static final int COLOR_ERROR = 0xFFF87171;

	private final AnvilRuntime runtime;
	private final Screen parent;
	private final Map<PermissionKind, PermissionDecision> permissions = new EnumMap<>(PermissionKind.class);

	private String draftMaxSteps;
	private String draftMaxRetries;
	private String draftMaxImages;
	private boolean llmCompaction;
	private boolean forgetRules;
	private String feedback = "";
	private int feedbackColor = COLOR_ERROR;

	private EditBox maxStepsBox;
	private EditBox maxRetriesBox;
	private EditBox maxImagesBox;

	public AnvilSettingsScreen(AnvilRuntime runtime, Screen parent) {
		super(Minecraft.getInstance(), Minecraft.getInstance().font, Component.literal("Anvil Settings"));
		this.runtime = runtime;
		this.parent = parent;
		AnvilConfig cfg = runtime.currentConfig();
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
		if (this.maxStepsBox != null) {
			captureDraftFields();
		}
		int formW = Math.min(360, this.width - 40);
		int x = (this.width - formW) / 2;
		int labelW = 104;
		int fieldX = x + labelW;
		int fieldW = formW - labelW;
		int y = 24;

		addRenderableWidget(ModelScreen.headerButton(this.font, fieldX, y, fieldW, runtime, this));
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

		addRenderableWidget(Button.builder(Component.literal("← Back"), b -> closeToParent())
				.bounds(x, 3, 52, 16).build());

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

		int saveW = Math.min(110, (formW - 8) / 2);
		addRenderableWidget(Button.builder(Component.literal("Save & Reload"), b -> saveAndClose())
				.bounds(x, y, saveW, 20).build());
		addRenderableWidget(Button.builder(Component.literal(compactionLabel()), b -> {
			llmCompaction = !llmCompaction;
			b.setMessage(Component.literal(compactionLabel()));
		}).bounds(x + saveW + 8, y, formW - saveW - 8, 20).build());
		y += 24;

		// Applied on click rather than on Save, so it works during a run and Back keeps it.
		addRenderableWidget(Button.builder(Component.literal(statusHudLabel()), b -> {
			String error = runtime.setStatusHud(!runtime.currentConfig().showStatusHud());
			feedback = error == null ? "" : error;
			feedbackColor = COLOR_ERROR;
			b.setMessage(Component.literal(statusHudLabel()));
		}).bounds(x, y, formW, 20).build());
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		graphics.fill(0, 0, this.width, this.height, COLOR_BG);
		int formW = Math.min(360, this.width - 40);
		int x = (this.width - formW) / 2;

		graphics.centeredText(this.font, "Anvil Settings", this.width / 2, 8, COLOR_TEXT);
		graphics.text(this.font, "Model", x, 29, COLOR_MUTED, false);
		graphics.text(this.font, "Steps / Retry / Img", x, 55, COLOR_MUTED, false);

		if (!feedback.isEmpty()) {
			graphics.centeredText(this.font, feedback, this.width / 2, 178, feedbackColor);
		}
		super.extractRenderState(graphics);
	}

	private void captureDraftFields() {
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

	private void saveAndClose() {
		captureDraftFields();
		int steps = parsePositive(draftMaxSteps, AnvilConfig.DEFAULT_MAX_STEPS);
		int retries = parseNonNegative(draftMaxRetries, AnvilConfig.DEFAULT_MAX_RETRIES);
		int images = parseNonNegative(draftMaxImages, AnvilConfig.DEFAULT_MAX_RETAINED_IMAGES);

		Map<String, String> permsMap = new LinkedHashMap<>();
		for (PermissionKind kind : PermissionKind.values()) {
			permsMap.put(kind.name(), permissions.getOrDefault(kind, PermissionDecision.ASK).name());
		}

		AnvilConfig current = runtime.currentConfig();
		AnvilConfig updated = current.withGeneral(
				steps,
				retries,
				images,
				llmCompaction,
				permsMap,
				current.rules().stream()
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

	@Override
	public void onClose() {
		closeToParent();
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

	private String statusHudLabel() {
		return "Status HUD: " + (runtime.currentConfig().showStatusHud() ? "ON" : "OFF");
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
