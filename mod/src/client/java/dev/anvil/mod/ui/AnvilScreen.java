package dev.anvil.mod.ui;

import dev.anvil.mod.bridge.AnvilRuntime;
import dev.anvil.mod.bridge.UndoHistory;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;

/**
 * Dedicated in-game chat and control screen for Anvil.
 * Keeps the world running live ({@link #isPauseScreen()} returns {@code false}).
 */
public final class AnvilScreen extends Screen {

	private static final int PADDING = 10;
	private static final int HEADER_HEIGHT = 24;
	private static final int FOOTER_HEIGHT = 56;
	private static final int LINE_HEIGHT = 11;
	private static final int ENTER_KEY = 257;
	private static final int KP_ENTER_KEY = 335;

	private static final int COLOR_BG = 0xCC121417;
	private static final int COLOR_PANEL = 0xE61C2026;
	private static final int COLOR_BORDER = 0xFF3A414D;
	private static final int COLOR_HEADER_TEXT = 0xFFFFFFFF;
	private static final int COLOR_MUTED = 0xFF9AA5B4;
	private static final int COLOR_USER = 0xFF7DD3FC;
	private static final int COLOR_ASSISTANT = 0xFF86EFAC;
	private static final int COLOR_TOOL = 0xFF94A3B8;
	private static final int COLOR_RETRY = 0xFFFDE047;
	private static final int COLOR_ERROR = 0xFFF87171;
	private static final int COLOR_SYSTEM = 0xFFC4B5FD;

	private final AnvilRuntime runtime;
	private final TranscriptStore store;
	private EditBox inputBox;
	private Button sendButton;
	private Button stopButton;
	private Button resumeButton;
	private Button allowButton;
	private Button alwaysAllowButton;
	private Button denyButton;
	private int scrollOffsetLines = 0;
	private long lastEntryId = 0;

	public AnvilScreen(AnvilRuntime runtime, TranscriptStore store) {
		super(Minecraft.getInstance(), Minecraft.getInstance().font, Component.literal("Anvil"));
		this.runtime = runtime;
		this.store = store;
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	protected void init() {
		int panelX = PADDING;
		int panelW = this.width - PADDING * 2;
		int inputY = this.height - FOOTER_HEIGHT + 6;
		int btnY = inputY + 24;

		this.inputBox = new EditBox(this.font, panelX + 6, inputY, panelW - 12, 18, Component.literal("Prompt"));
		this.inputBox.setMaxLength(1_000);
		this.inputBox.setHint(Component.literal("Ask Anvil (or type a follow-up while running)..."));
		addRenderableWidget(this.inputBox);
		setInitialFocus(this.inputBox);

		int x = panelX + 6;
		this.sendButton = addRenderableWidget(Button.builder(Component.literal("Send"), b -> submitInput())
				.bounds(x, btnY, 54, 18).build());
		x += 58;
		this.stopButton = addRenderableWidget(Button.builder(Component.literal("Stop"), b -> runtime.stop())
				.bounds(x, btnY, 48, 18).build());
		x += 52;
		this.resumeButton = addRenderableWidget(Button.builder(Component.literal("Resume"), b -> runtime.resume())
				.bounds(x, btnY, 60, 18).build());
		x += 64;
		addRenderableWidget(Button.builder(Component.literal("Undo"), b -> triggerUndo())
				.bounds(x, btnY, 48, 18).build());
		x += 52;
		addRenderableWidget(Button.builder(Component.literal("Clear"), b -> {
			runtime.clearHistory();
			scrollOffsetLines = 0;
		}).bounds(x, btnY, 48, 18).build());
		x += 52;
		addRenderableWidget(Button.builder(Component.literal("Settings"),
				b -> Minecraft.getInstance().gui.setScreen(new AnvilSettingsScreen(runtime, this)))
				.bounds(x, btnY, 58, 18).build());

		this.allowButton = addRenderableWidget(Button.builder(Component.literal("Allow"),
				b -> store.resolvePendingApproval(true))
				.bounds(panelX + panelW - 176, HEADER_HEIGHT + PADDING + 4, 52, 18).build());
		this.alwaysAllowButton = addRenderableWidget(Button.builder(Component.literal("Always"),
				b -> {
					TranscriptStore.PendingApproval pending = store.pendingApproval();
					if (pending != null) {
						runtime.allowCategoryPermanently(pending.kind());
					}
				})
				.bounds(panelX + panelW - 120, HEADER_HEIGHT + PADDING + 4, 56, 18).build());
		this.denyButton = addRenderableWidget(Button.builder(Component.literal("Deny"),
				b -> store.resolvePendingApproval(false))
				.bounds(panelX + panelW - 60, HEADER_HEIGHT + PADDING + 4, 54, 18).build());
		this.allowButton.setVisible(false);
		this.allowButton.active = false;
		this.alwaysAllowButton.setVisible(false);
		this.alwaysAllowButton.active = false;
		this.denyButton.setVisible(false);
		this.denyButton.active = false;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		int panelX = PADDING;
		int panelY = PADDING;
		int panelW = this.width - PADDING * 2;
		int panelH = this.height - PADDING * 2;

		graphics.fill(panelX, panelY, panelX + panelW, panelY + panelH, COLOR_BG);
		graphics.fill(panelX, panelY, panelX + panelW, panelY + HEADER_HEIGHT, COLOR_PANEL);
		graphics.fill(panelX, panelY + HEADER_HEIGHT - 1, panelX + panelW, panelY + HEADER_HEIGHT, COLOR_BORDER);

		// Header: title + live status + token count.
		graphics.text(this.font, "Anvil", panelX + 8, panelY + 8, COLOR_HEADER_TEXT, false);
		String statusText = store.status();
		int tokens = store.estimatedTokens();
		String meta = tokens > 0 ? statusText + "  |  ~" + tokens + " tok" : statusText;
		graphics.text(
				this.font,
				meta,
				panelX + panelW - 8 - this.font.width(meta),
				panelY + 8,
				COLOR_MUTED,
				false
		);

		TranscriptStore.PendingApproval approval = store.pendingApproval();
		boolean hasApproval = approval != null;
		this.allowButton.setVisible(hasApproval);
		this.allowButton.active = hasApproval;
		this.alwaysAllowButton.setVisible(hasApproval);
		this.alwaysAllowButton.active = hasApproval;
		this.denyButton.setVisible(hasApproval);
		this.denyButton.active = hasApproval;

		int transcriptTop = panelY + HEADER_HEIGHT + 4;
		if (hasApproval) {
			int bannerH = 26;
			graphics.fill(panelX + 4, transcriptTop, panelX + panelW - 4, transcriptTop + bannerH, 0xE63B2F12);
			String prompt = "Approve " + approval.toolName() + " (" + approval.kind() + ")?";
			int maxPromptW = Math.max(40, panelW - 192);
			String clipped = this.font.plainSubstrByWidth(prompt, maxPromptW);
			graphics.text(this.font, clipped, panelX + 10, transcriptTop + 9, COLOR_RETRY, false);
			transcriptTop += bannerH + 4;
		}

		int transcriptBottom = this.height - FOOTER_HEIGHT;
		int transcriptWidth = panelW - 16;

		// Build wrapped lines from transcript entries.
		List<TranscriptStore.Entry> entries = store.snapshotEntries();
		long latestId = entries.isEmpty() ? 0 : entries.getLast().id();
		if (latestId != lastEntryId) {
			lastEntryId = latestId;
			// Only auto-follow if the user is already scrolled to the bottom.
			if (scrollOffsetLines == 0) {
				scrollOffsetLines = 0;
			}
		}

		List<RenderLine> lines = wrapEntries(this.font, entries, transcriptWidth);
		int visibleLines = Math.max(1, (transcriptBottom - transcriptTop) / LINE_HEIGHT);
		int maxScroll = Math.max(0, lines.size() - visibleLines);
		scrollOffsetLines = Math.max(0, Math.min(scrollOffsetLines, maxScroll));
		int startIdx = Math.max(0, lines.size() - visibleLines - scrollOffsetLines);
		int endIdx = Math.min(lines.size(), startIdx + visibleLines);

		graphics.enableScissor(panelX + 6, transcriptTop, panelX + panelW - 6, transcriptBottom);
		int y = transcriptTop + 2;
		for (int i = startIdx; i < endIdx; i++) {
			RenderLine line = lines.get(i);
			graphics.text(this.font, line.text, panelX + 8, y, line.color, false);
			y += LINE_HEIGHT;
		}
		graphics.disableScissor();

		// Update button enabled states dynamically.
		boolean running = runtime.isRunning();
		this.stopButton.active = running;
		this.resumeButton.active = runtime.canResume();
		this.sendButton.setMessage(Component.literal(running ? "Steer" : "Send"));

		super.extractRenderState(graphics);
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (event.key() == ENTER_KEY || event.key() == KP_ENTER_KEY) {
			submitInput();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		scrollOffsetLines += (int) Math.round(scrollY * 2.0);
		if (scrollOffsetLines < 0) {
			scrollOffsetLines = 0;
		}
		return true;
	}

	private void submitInput() {
		String value = this.inputBox.getValue().trim();
		if (value.isEmpty()) {
			return;
		}
		this.inputBox.setValue("");
		if (runtime.isRunning()) {
			runtime.steer(value);
		} else {
			runtime.ask(value);
		}
		scrollOffsetLines = 0;
	}

	private void triggerUndo() {
		Thread t = new Thread(() -> {
			UndoHistory.UndoOutcome outcome = UndoHistory.undoLatest(dev.anvil.core.tool.ToolContext.noop());
			store.add(TranscriptStore.EntryKind.SYSTEM, outcome.message());
		}, "anvil-undo");
		t.setDaemon(true);
		t.start();
	}

	private static List<RenderLine> wrapEntries(Font font, List<TranscriptStore.Entry> entries, int maxWidth) {
		List<RenderLine> result = new ArrayList<>();
		for (TranscriptStore.Entry entry : entries) {
			String prefix = switch (entry.kind()) {
				case USER -> "You: ";
				case ASSISTANT -> "Anvil: ";
				case TOOL -> "  → ";
				case RETRY -> "  ↻ ";
				case ERROR -> "Error: ";
				case SYSTEM -> "• ";
			};
			int color = switch (entry.kind()) {
				case USER -> COLOR_USER;
				case ASSISTANT -> COLOR_ASSISTANT;
				case TOOL -> COLOR_TOOL;
				case RETRY -> COLOR_RETRY;
				case ERROR -> COLOR_ERROR;
				case SYSTEM -> COLOR_SYSTEM;
			};
			for (FormattedCharSequence seq : font.split(Component.literal(prefix + entry.text()), Math.max(40, maxWidth))) {
				result.add(new RenderLine(seq, color));
			}
		}
		return result;
	}

	private record RenderLine(FormattedCharSequence text, int color) {}
}
