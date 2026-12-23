package dev.anvil.mod.ui;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.mod.bridge.AnvilRuntime;
import dev.anvil.mod.bridge.UndoHistory;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Dedicated in-game chat and control screen for Anvil.
 * Keeps the world running live ({@link #isPauseScreen()} returns {@code false}).
 */
public final class AnvilScreen extends Screen {

	private static final int PADDING = 10;
	private static final int HEADER_HEIGHT = 24;
	private static final int FOOTER_HEIGHT = 56;
	private static final int MAX_IMAGE_WIDTH = 260;
	private static final int MAX_IMAGE_HEIGHT = 195;
	private static final int IMAGE_PADDING_Y = 4;
	private static final int IMAGE_INDENT = 18;
	private static final int DETAIL_INDENT = 18;
	private static final int NO_ENTRY = -1;
	private static final int ENTER_KEY = 257;
	private static final int KP_ENTER_KEY = 335;

	private static final int COLOR_BG = 0xCC121417;
	private static final int COLOR_PANEL = 0xE61C2026;
	private static final int COLOR_BORDER = 0xFF3A414D;
	private static final int COLOR_HEADER_TEXT = 0xFFFFFFFF;
	private static final int COLOR_MUTED = 0xFF9AA5B4;
	private static final int COLOR_USER_TEXT = 0xFFF1F5F9;
	private static final int COLOR_USER_BUBBLE = 0xFF1E3A4F;
	private static final int COLOR_USER_BUBBLE_BORDER = 0xFF3B6E8F;
	private static final int COLOR_ASSISTANT = 0xFFE2E8F0;
	private static final int COLOR_TOOL = 0xFF94A3B8;
	private static final int COLOR_TOOL_ARGS = 0xFF64748B;
	private static final int COLOR_TOOL_HOVER = 0x33FFFFFF;
	private static final int COLOR_TOOL_DETAIL = 0xFFCBD5E1;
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
	private int scrollOffsetPx = 0;
	private int lastScrollTopPx = 0;
	private long toggledEntryId = NO_ENTRY;
	private double mouseX = -1;
	private double mouseY = -1;
	private int lastTranscriptTop = 0;
	private int lastTranscriptBottom = 0;
	private int lastTranscriptLeft = 0;
	private int lastTranscriptRight = 0;
	private final List<ToolHitBox> toolHitBoxes = new ArrayList<>();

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
			TranscriptImageCache.clear();
			runtime.clearHistory();
			followTail();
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
		int contentLeft = panelX + 8;
		int transcriptWidth = panelW - 16;

		// Build wrapped rows (text + inline images) from transcript entries.
		List<TranscriptStore.Entry> entries = store.snapshotEntries();
		Set<Long> expanded = store.snapshotExpanded();

		List<RenderRow> rows = buildRows(this.font, entries, expanded, contentLeft, transcriptWidth);
		int totalHeight = 0;
		for (RenderRow row : rows) {
			totalHeight += row.height();
		}
		int viewHeight = Math.max(1, transcriptBottom - transcriptTop - 4);
		int maxScrollPx = Math.max(0, totalHeight - viewHeight);
		if (toggledEntryId != NO_ENTRY) {
			scrollOffsetPx = offsetAfterToggle(rows, toggledEntryId, viewHeight, maxScrollPx);
			toggledEntryId = NO_ENTRY;
		}
		scrollOffsetPx = Math.max(0, Math.min(scrollOffsetPx, maxScrollPx));
		lastScrollTopPx = maxScrollPx - scrollOffsetPx;

		lastTranscriptLeft = panelX + 6;
		lastTranscriptRight = panelX + panelW - 6;
		lastTranscriptTop = transcriptTop;
		lastTranscriptBottom = transcriptBottom;
		toolHitBoxes.clear();

		int y = totalHeight > viewHeight
				? transcriptTop + 2 - (maxScrollPx - scrollOffsetPx)
				: transcriptTop + 2;

		graphics.enableScissor(lastTranscriptLeft, transcriptTop, lastTranscriptRight, transcriptBottom);
		for (RenderRow row : rows) {
			int rowH = row.height();
			int rowBottom = y + rowH;
			if (rowBottom >= transcriptTop && y <= transcriptBottom) {
				switch (row) {
					case TextRow textRow -> {
						if (textRow.clickable()) {
							ToolHitBox hit = new ToolHitBox(
									textRow.entryId(),
									Math.max(transcriptTop, y),
									Math.min(transcriptBottom, rowBottom)
							);
							toolHitBoxes.add(hit);
							if (isOverTranscript(mouseX, mouseY) && hit.contains(mouseY)) {
								graphics.fill(lastTranscriptLeft, y, lastTranscriptRight, rowBottom, COLOR_TOOL_HOVER);
							}
						}
						graphics.text(this.font, textRow.text(), contentLeft + textRow.indent(), y, textRow.color(), false);
					}
					case BubbleRow bubbleRow -> drawBubble(graphics, bubbleRow, y);
					case GapRow gap -> {
					}
					case ImageRow imgRow -> {
						int imgX = contentLeft + IMAGE_INDENT;
						int imgY = y + 2;
						graphics.fill(
								imgX - 1,
								imgY - 1,
								imgX + imgRow.drawWidth() + 1,
								imgY + imgRow.drawHeight() + 1,
								COLOR_BORDER
						);
						graphics.blit(
								GuiPipeline.TEXTURED,
								imgRow.texture().id(),
								imgX,
								imgY,
								0f,
								0f,
								imgRow.drawWidth(),
								imgRow.drawHeight(),
								imgRow.drawWidth(),
								imgRow.drawHeight()
						);
					}
				}
			}
			y = rowBottom;
		}
		graphics.disableScissor();

		// Update button enabled states dynamically.
		boolean running = runtime.isRunning();
		this.stopButton.active = running;
		this.resumeButton.active = runtime.canResume();
		this.sendButton.setMessage(Component.literal(running ? "Steer" : "Send"));

		super.extractRenderState(graphics);
	}

	private void drawBubble(GuiGraphicsExtractor graphics, BubbleRow row, int top) {
		TranscriptLayout.Bubble bubble = row.bubble();
		int left = bubble.x();
		int right = left + bubble.width();
		int bottom = top + bubble.height();
		// Edges stop one pixel short of each corner to round the bubble off.
		graphics.fill(left + 1, top, right - 1, top + 1, COLOR_USER_BUBBLE_BORDER);
		graphics.fill(left + 1, bottom - 1, right - 1, bottom, COLOR_USER_BUBBLE_BORDER);
		graphics.fill(left, top + 1, left + 1, bottom - 1, COLOR_USER_BUBBLE_BORDER);
		graphics.fill(right - 1, top + 1, right, bottom - 1, COLOR_USER_BUBBLE_BORDER);
		graphics.fill(left + 1, top + 1, right - 1, bottom - 1, COLOR_USER_BUBBLE);

		int textY = top + bubble.textY();
		for (FormattedCharSequence line : row.lines()) {
			graphics.text(this.font, line, bubble.textX(), textY, COLOR_USER_TEXT, false);
			textY += TranscriptLayout.LINE_HEIGHT;
		}
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		if (event.isLeftMouse() && isOverTranscript(event.x(), event.y())) {
			for (int i = toolHitBoxes.size() - 1; i >= 0; i--) {
				ToolHitBox hit = toolHitBoxes.get(i);
				if (hit.contains(event.y())) {
					store.toggleExpanded(hit.entryId());
					toggledEntryId = hit.entryId();
					return true;
				}
			}
		}
		return super.mouseClicked(event, doubleClick);
	}

	@Override
	public void mouseMoved(double x, double y) {
		this.mouseX = x;
		this.mouseY = y;
		super.mouseMoved(x, y);
	}

	private boolean isOverTranscript(double x, double y) {
		return x >= lastTranscriptLeft
				&& x <= lastTranscriptRight
				&& y >= lastTranscriptTop
				&& y <= lastTranscriptBottom;
	}

	private int offsetAfterToggle(List<RenderRow> rows, long entryId, int viewHeight, int maxScrollPx) {
		int headerTop = -1;
		int entryBottom = 0;
		int y = 0;
		for (RenderRow row : rows) {
			if (row.entryId() == entryId) {
				headerTop = headerTop < 0 ? y : headerTop;
				entryBottom = y + row.height();
			}
			y += row.height();
		}
		if (headerTop < 0) {
			return scrollOffsetPx;
		}
		return TranscriptLayout.offsetAfterToggle(
				scrollOffsetPx == 0, lastScrollTopPx, headerTop, entryBottom, viewHeight, maxScrollPx);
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
		toggledEntryId = NO_ENTRY;
		scrollOffsetPx += (int) Math.round(scrollY * TranscriptLayout.LINE_HEIGHT * 2.0);
		if (scrollOffsetPx < 0) {
			scrollOffsetPx = 0;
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
		followTail();
	}

	private void followTail() {
		scrollOffsetPx = 0;
		toggledEntryId = NO_ENTRY;
	}

	private void triggerUndo() {
		Thread t = new Thread(() -> {
			UndoHistory.UndoOutcome outcome = UndoHistory.undoLatest(dev.anvil.core.tool.ToolContext.noop());
			store.add(TranscriptStore.EntryKind.SYSTEM, outcome.message());
		}, "anvil-undo");
		t.setDaemon(true);
		t.start();
	}

	private static List<RenderRow> buildRows(
			Font font,
			List<TranscriptStore.Entry> entries,
			Set<Long> expanded,
			int contentLeft,
			int maxWidth
	) {
		List<RenderRow> result = new ArrayList<>();
		int safeWidth = Math.max(40, maxWidth);
		int detailWidth = Math.max(40, safeWidth - DETAIL_INDENT);
		int maxImgWidth = Math.min(MAX_IMAGE_WIDTH, Math.max(40, safeWidth - IMAGE_INDENT - 8));

		TranscriptStore.EntryKind previous = null;
		for (TranscriptStore.Entry entry : entries) {
			int gap = TranscriptLayout.gapBetween(previous, entry.kind());
			previous = entry.kind();
			if (gap > 0) {
				result.add(new GapRow(gap));
			}
			if (entry.kind() == TranscriptStore.EntryKind.USER) {
				result.add(bubbleRow(font, entry, contentLeft, safeWidth));
				continue;
			}
			if (entry.kind() == TranscriptStore.EntryKind.TOOL) {
				appendToolRows(result, font, entry, expanded.contains(entry.id()), safeWidth, detailWidth, maxImgWidth);
				continue;
			}

			// USER and TOOL entries never reach these switches; they only share a branch to stay exhaustive.
			String prefix = switch (entry.kind()) {
				case USER, ASSISTANT, TOOL -> "";
				case RETRY -> "  ↻ ";
				case ERROR -> "Error: ";
				case SYSTEM -> "• ";
			};
			int color = switch (entry.kind()) {
				case USER, ASSISTANT, TOOL -> COLOR_ASSISTANT;
				case RETRY -> COLOR_RETRY;
				case ERROR -> COLOR_ERROR;
				case SYSTEM -> COLOR_SYSTEM;
			};

			// A streamed reply can open with blank lines, which would stack on top of the entry gap.
			String body = entry.kind() == TranscriptStore.EntryKind.ASSISTANT ? entry.text().stripLeading() : entry.text();
			for (FormattedCharSequence seq : font.split(Component.literal(prefix + body), safeWidth)) {
				result.add(new TextRow(entry.id(), false, seq, color, 0));
			}
			appendImageRows(result, font, entry, maxImgWidth);
		}
		return result;
	}

	private static BubbleRow bubbleRow(Font font, TranscriptStore.Entry entry, int contentLeft, int contentWidth) {
		List<FormattedCharSequence> lines =
				font.split(Component.literal(entry.text()), TranscriptLayout.bubbleWrapWidth(contentWidth));
		int longest = 0;
		for (FormattedCharSequence line : lines) {
			longest = Math.max(longest, font.width(line));
		}
		return new BubbleRow(
				entry.id(), lines, TranscriptLayout.userBubble(contentLeft, contentWidth, longest, lines.size()));
	}

	private static void appendToolRows(
			List<RenderRow> out,
			Font font,
			TranscriptStore.Entry entry,
			boolean expanded,
			int headerWidth,
			int detailWidth,
			int maxImgWidth
	) {
		String header = TranscriptLayout.toolHeader(entry, expanded);
		if (font.width(header) > headerWidth) {
			header = font.plainSubstrByWidth(header, headerWidth - font.width("...")) + "...";
		}
		int color = entry.tool().status() == TranscriptStore.ToolStatus.ERROR ? COLOR_ERROR : COLOR_TOOL;
		out.add(new TextRow(entry.id(), true, Component.literal(header).getVisualOrderText(), color, 0));
		if (!expanded) {
			return;
		}

		if (!entry.tool().args().isEmpty()) {
			appendDetailRows(out, font, entry.id(), "args: " + entry.tool().args(), COLOR_TOOL_ARGS, detailWidth);
		}
		if (!entry.detail().isEmpty()) {
			appendDetailRows(out, font, entry.id(), entry.detail(), COLOR_TOOL_DETAIL, detailWidth);
		} else if (entry.images().isEmpty()) {
			boolean running = entry.tool().status() == TranscriptStore.ToolStatus.RUNNING;
			String placeholder = running ? "(waiting for result)" : "(no output)";
			appendDetailRows(out, font, entry.id(), placeholder, COLOR_MUTED, detailWidth);
		}
		appendImageRows(out, font, entry, maxImgWidth);
	}

	private static void appendDetailRows(
			List<RenderRow> out,
			Font font,
			long entryId,
			String text,
			int color,
			int maxWidth
	) {
		for (String rawLine : text.split("\\R", -1)) {
			String line = rawLine.isEmpty() ? " " : rawLine;
			for (FormattedCharSequence seq : font.split(Component.literal(line), maxWidth)) {
				out.add(new TextRow(entryId, false, seq, color, DETAIL_INDENT));
			}
		}
	}

	private static void appendImageRows(
			List<RenderRow> out,
			Font font,
			TranscriptStore.Entry entry,
			int maxImgWidth
	) {
		List<ContentBlock.Image> images = entry.images();
		for (int i = 0; i < images.size(); i++) {
			TranscriptImageCache.CachedTexture texture = TranscriptImageCache.getOrCreate(entry.id(), i, images.get(i));
			if (texture == null) {
				out.add(new TextRow(
						entry.id(),
						false,
						Component.literal("[image unavailable]").getVisualOrderText(),
						COLOR_MUTED,
						DETAIL_INDENT
				));
				continue;
			}
			double scaleW = (double) maxImgWidth / texture.width();
			double scaleH = (double) MAX_IMAGE_HEIGHT / texture.height();
			double scale = Math.min(1.0, Math.min(scaleW, scaleH));
			int drawW = Math.max(1, (int) Math.round(texture.width() * scale));
			int drawH = Math.max(1, (int) Math.round(texture.height() * scale));
			out.add(new ImageRow(entry.id(), texture, drawW, drawH));
		}
	}

	private sealed interface RenderRow permits TextRow, BubbleRow, ImageRow, GapRow {
		long entryId();

		int height();
	}

	private record TextRow(long entryId, boolean clickable, FormattedCharSequence text, int color, int indent)
			implements RenderRow {
		@Override
		public int height() {
			return TranscriptLayout.LINE_HEIGHT;
		}
	}

	private record BubbleRow(long entryId, List<FormattedCharSequence> lines, TranscriptLayout.Bubble bubble)
			implements RenderRow {
		@Override
		public int height() {
			return bubble.height();
		}
	}

	/** Spacing between entries. It belongs to no entry, so scroll-on-toggle lands on the header itself. */
	private record GapRow(int height) implements RenderRow {
		@Override
		public long entryId() {
			return NO_ENTRY;
		}
	}

	private record ImageRow(long entryId, TranscriptImageCache.CachedTexture texture, int drawWidth, int drawHeight)
			implements RenderRow {
		@Override
		public int height() {
			return drawHeight + IMAGE_PADDING_Y;
		}
	}

	private record ToolHitBox(long entryId, int top, int bottom) {
		boolean contains(double y) {
			return y >= top && y < bottom;
		}
	}
}
