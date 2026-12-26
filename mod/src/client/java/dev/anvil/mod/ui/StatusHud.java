package dev.anvil.mod.ui;

import dev.anvil.mod.bridge.AnvilRuntime;
import dev.anvil.mod.bridge.SessionTab;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.sounds.SoundEvents;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * One line in the top-left corner saying what the agent is doing while no Anvil screen is open.
 * Also replaces the vanilla completion/failure/approval toasts, playing the same quiet chime.
 */
public final class StatusHud implements HudElement, Consumer<Notice> {

	private static final int COLOR_PANEL = 0xE61C2026;
	private static final int COLOR_BORDER = 0xFF3A414D;
	private static final int COLOR_TEXT = 0xFFE2E8F0;
	private static final int COLOR_WORKING = 0xFF60A5FA;
	private static final int COLOR_APPROVAL = 0xFFCA8A04;
	private static final int COLOR_RETRYING = 0xFFFDE047;
	private static final int COLOR_STOPPING = 0xFF9AA5B4;
	private static final int COLOR_FINISHED = 0xFF22C55E;
	private static final int COLOR_FAILED = 0xFFEF4444;

	private static final long NOTICE_DISPLAY_MS = 8_000;
	private static final float CHIME_VOLUME = 0.35f;

	private static final int MARGIN = 4;
	private static final int HEIGHT = 15;
	private static final int MAX_WIDTH = 220;
	private static final int ACCENT_WIDTH = 2;
	/** From the left edge of the box: border, accent bar and a gap. */
	private static final int TEXT_LEFT = 1 + ACCENT_WIDTH + 4;
	private static final int TEXT_RIGHT = 5;

	private final AnvilRuntime runtime;
	private final KeyMapping openUiKey;
	/** Recent completion, pause and failure notices keyed by tab id. Client thread only. */
	private final Map<Integer, HudStatus.RecentNotice> notices = new HashMap<>();

	public StatusHud(AnvilRuntime runtime, KeyMapping openUiKey) {
		this.runtime = Objects.requireNonNull(runtime, "runtime must not be null");
		this.openUiKey = Objects.requireNonNull(openUiKey, "openUiKey must not be null");
	}

	@Override
	public void accept(Notice notice) {
		Minecraft client = Minecraft.getInstance();
		client.execute(() -> recordNotice(client, notice));
	}

	private void recordNotice(Minecraft client, Notice notice) {
		boolean screenOpen = client.gui.screen() instanceof AnvilScreen;
		if (!notice.isNews(screenOpen, runtime.activeTab().id())) {
			return;
		}
		if (notice.kind() != Notice.Kind.NEEDS_APPROVAL) {
			long nowMs = System.currentTimeMillis();
			notices.put(notice.tabId(), new HudStatus.RecentNotice(
					notice.tabId(), notice.kind(), nowMs + NOTICE_DISPLAY_MS));
		}
		client.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.NOTE_BLOCK_CHIME, 1.0f, CHIME_VOLUME));
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		Minecraft client = Minecraft.getInstance();
		Screen screen = client.gui.screen();
		if (screen instanceof AnvilScreen) {
			notices.remove(runtime.activeTab().id());
			return;
		}
		if (screen instanceof AnvilSettingsScreen || screen instanceof ModelScreen) {
			return;
		}
		long nowMs = System.currentTimeMillis();
		notices.values().removeIf(notice -> notice.expiresAtMs() <= nowMs);
		if (!runtime.currentConfig().showStatusHud()) {
			return;
		}
		String keyLabel = openUiKey.isUnbound() ? "" : openUiKey.getTranslatedKeyMessage().getString();
		Optional<HudStatus.Display> selected = HudStatus.select(
				snapshots(), List.copyOf(notices.values()), runtime.activeTab().id(), nowMs, keyLabel);
		selected.ifPresent(display -> draw(graphics, client.font, display));
	}

	private List<HudStatus.TabSnapshot> snapshots() {
		return runtime.tabs().stream().map(StatusHud::snapshot).toList();
	}

	private static HudStatus.TabSnapshot snapshot(SessionTabs.Tab<SessionTab> tab) {
		TranscriptStore transcript = tab.content().transcript();
		TranscriptStore.PendingApproval approval = transcript.pendingApproval();
		return new HudStatus.TabSnapshot(
				tab.id(),
				tab.title(),
				tab.content().isRunning(),
				transcript.activity(),
				approval != null,
				approval == null ? "" : approval.toolName());
	}

	private static void draw(GuiGraphicsExtractor graphics, Font font, HudStatus.Display display) {
		int maxWidth = Math.min(MAX_WIDTH, graphics.guiWidth() / 2);
		String text = display.fit(maxWidth - TEXT_LEFT - TEXT_RIGHT, font::width);
		int width = Math.min(maxWidth, TEXT_LEFT + font.width(text) + TEXT_RIGHT);
		int left = MARGIN;
		int top = MARGIN;
		int right = left + width;
		int bottom = top + HEIGHT;

		graphics.fill(left + 1, top + 1, right - 1, bottom - 1, COLOR_PANEL);
		graphics.fill(left, top, right, top + 1, COLOR_BORDER);
		graphics.fill(left, bottom - 1, right, bottom, COLOR_BORDER);
		graphics.fill(left, top + 1, left + 1, bottom - 1, COLOR_BORDER);
		graphics.fill(right - 1, top + 1, right, bottom - 1, COLOR_BORDER);
		graphics.fill(left + 1, top + 1, left + 1 + ACCENT_WIDTH, bottom - 1, accent(display.tone()));
		graphics.text(font, text, left + TEXT_LEFT, top + 3, COLOR_TEXT, false);
	}

	private static int accent(HudStatus.Tone tone) {
		return switch (tone) {
			case WORKING -> COLOR_WORKING;
			case APPROVAL -> COLOR_APPROVAL;
			case RETRYING -> COLOR_RETRYING;
			case STOPPING -> COLOR_STOPPING;
			case FINISHED -> COLOR_FINISHED;
			case FAILED -> COLOR_FAILED;
		};
	}
}
