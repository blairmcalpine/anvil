package dev.anvil.mod.ui;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.mod.bridge.AnvilRuntime;
import dev.anvil.mod.bridge.SessionTab;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Dedicated in-game chat and control screen for Anvil.
 * Keeps the world running live ({@link #isPauseScreen()} returns {@code false}).
 */
public final class AnvilScreen extends Screen {

	private static final int PADDING = 10;
	private static final int HEADER_HEIGHT = 24;
	private static final int TAB_BAR_HEIGHT = 16;
	private static final int TRANSCRIPT_TOP = PADDING + HEADER_HEIGHT + TAB_BAR_HEIGHT + 4;
	private static final int FOOTER_HEIGHT = 64;
	private static final int BANNER_HEIGHT = 26;
	private static final int MAX_APPROVAL_LINES = 10;
	/** Transcript that stays visible above a long approval prompt. */
	private static final int MIN_TRANSCRIPT_HEIGHT = 44;
	private static final int MAX_IMAGE_WIDTH = 260;
	private static final int MAX_IMAGE_HEIGHT = 195;
	private static final int IMAGE_PADDING_Y = 4;
	private static final int IMAGE_INDENT = 18;
	private static final int DETAIL_INDENT = 18;
	private static final int NO_ENTRY = -1;
	private static final int NO_TAB = 0;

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
	private static final int COLOR_ERROR_BG = 0x332A0F12;
	private static final int COLOR_ERROR_EDGE = 0xFFB91C1C;
	private static final int COLOR_LINK = 0xFF60A5FA;
	private static final int COLOR_BANNER = 0xF02A2414;
	private static final int COLOR_BANNER_EDGE = 0xFFCA8A04;
	private static final int COLOR_SYSTEM = 0xFFC4B5FD;
	private static final int COLOR_TAB = 0xFF252B34;
	private static final int COLOR_TAB_ACTIVE = 0xFF1E3A4F;
	private static final int COLOR_TAB_ACCENT = 0xFF60A5FA;

	private final AnvilRuntime runtime;
	private final Map<Integer, TabView> tabViews = new HashMap<>();
	private int shownTabId = NO_TAB;
	private int firstVisibleTab = 0;
	private TranscriptStore.PendingApproval shownApproval;
	private EditBox inputBox;
	private Button sendButton;
	private Button stopButton;
	private Button resumeButton;
	private Button allowButton;
	private Button alwaysAllowButton;
	private Button denyButton;
	private long toggledEntryId = NO_ENTRY;
	private double mouseX = -1;
	private double mouseY = -1;
	private int lastTranscriptTop = 0;
	private int lastTranscriptBottom = 0;
	private int lastTranscriptLeft = 0;
	private int lastTranscriptRight = 0;
	private final List<ToolHitBox> toolHitBoxes = new ArrayList<>();

	public AnvilScreen(AnvilRuntime runtime) {
		super(Minecraft.getInstance(), Minecraft.getInstance().font, Component.literal("Anvil"));
		this.runtime = runtime;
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

		saveDraft();
		this.inputBox = new EditBox(this.font, panelX + 6, inputY, panelW - 12, 18, Component.literal("Prompt"));
		this.inputBox.setMaxLength(1_000);
		this.inputBox.setHint(Component.literal("Ask Anvil (or type a follow-up while running)..."));
		addRenderableWidget(this.inputBox);
		this.shownTabId = NO_TAB;
		syncActiveTab();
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
		addRenderableWidget(Button.builder(Component.literal("Undo"), b -> revertWorld(runtime::undo))
				.bounds(x, btnY, 38, 18).build());
		x += 42;
		addRenderableWidget(Button.builder(Component.literal("Redo"), b -> revertWorld(runtime::redo))
				.bounds(x, btnY, 38, 18).build());
		x += 42;
		addRenderableWidget(Button.builder(Component.literal("Clear"), b -> {
			TranscriptImageCache.clear();
			runtime.clearHistory();
			followTail();
		}).bounds(x, btnY, 48, 18).build());
		x += 52;
		addRenderableWidget(Button.builder(Component.literal("Settings"),
				b -> Minecraft.getInstance().gui.setScreen(new AnvilSettingsScreen(runtime, this)))
				.bounds(x, btnY, 58, 18).build());
		x += 62;
		addRenderableWidget(Button.builder(Component.literal("History"),
				b -> Minecraft.getInstance().gui.setScreen(new AnvilSessionsScreen(runtime, this)))
				.bounds(x, btnY, 52, 18).build());

		int bannerButtonY = bannerTop() + 4;
		this.allowButton = addRenderableWidget(Button.builder(Component.literal("Allow"),
				b -> resolveShownApproval(true))
				.bounds(panelX + panelW - 176, bannerButtonY, 52, 18).build());
		this.alwaysAllowButton = addRenderableWidget(Button.builder(Component.literal("Always"),
				b -> {
					if (shownApproval != null) {
						runtime.allowAlways(shownApproval);
					}
				})
				.bounds(panelX + panelW - 120, bannerButtonY, 56, 18).build());
		this.denyButton = addRenderableWidget(Button.builder(Component.literal("Skip"),
				b -> skipShownApproval())
				.bounds(panelX + panelW - 60, bannerButtonY, 54, 18).build());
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
		syncActiveTab();
		TranscriptStore store = runtime.activeTab().content().transcript();
		TabView view = tabViews.get(shownTabId);

		graphics.fill(panelX, panelY, panelX + panelW, panelY + panelH, COLOR_BG);
		graphics.fill(panelX, panelY, panelX + panelW, panelY + HEADER_HEIGHT, COLOR_PANEL);
		graphics.fill(panelX, panelY + HEADER_HEIGHT - 1, panelX + panelW, panelY + HEADER_HEIGHT, COLOR_BORDER);

		// Header: title + context size. What the agent is doing lives at the bottom of the transcript.
		graphics.text(this.font, "Anvil", panelX + 8, panelY + 8, COLOR_HEADER_TEXT, false);
		int tokens = store.estimatedTokens();
		if (tokens > 0) {
			String meta = "~" + tokens + " tok";
			graphics.text(this.font, meta, panelX + panelW - 8 - this.font.width(meta), panelY + 8, COLOR_MUTED, false);
		}

		drawTabBar(graphics);

		TranscriptStore.PendingApproval approval = store.pendingApproval();
		this.shownApproval = approval;
		boolean hasApproval = approval != null;
		this.allowButton.setVisible(hasApproval);
		this.allowButton.active = hasApproval;
		boolean offerAlways = hasApproval && !approval.always().isEmpty();
		this.alwaysAllowButton.setVisible(offerAlways);
		this.alwaysAllowButton.active = offerAlways;
		this.denyButton.setVisible(hasApproval);
		this.denyButton.active = hasApproval;

		int transcriptTop = TRANSCRIPT_TOP;
		int transcriptBottom = this.height - FOOTER_HEIGHT;
		if (hasApproval) {
			transcriptBottom = drawApprovalBanner(graphics, approval, panelX, panelW) - 2;
		}
		int contentLeft = panelX + 8;
		int transcriptWidth = panelW - 16;

		// Build wrapped rows (text + inline images) from transcript entries.
		List<TranscriptStore.Entry> entries = store.snapshotEntries();
		Set<Long> expanded = store.snapshotExpanded();
		boolean running = runtime.isRunning();
		RowAction resumeAction = !running && runtime.canResume() ? RowAction.RESUME : RowAction.NONE;

		List<RenderRow> rows = buildRows(this.font, entries, expanded, contentLeft, transcriptWidth, resumeAction);
		String activity = TranscriptLayout.activityLine(store.activity(), System.currentTimeMillis());
		if (!activity.isEmpty()) {
			int color = store.activity().kind() == TranscriptStore.ActivityKind.RETRYING ? COLOR_RETRY : COLOR_MUTED;
			rows.add(new GapRow(TranscriptLayout.activityGap(entries.isEmpty() ? null : entries.getLast().kind())));
			String clipped = clip(this.font, activity, transcriptWidth);
			rows.add(new TextRow(NO_ENTRY, RowAction.NONE, Component.literal(clipped).getVisualOrderText(), color, 0));
		}
		int totalHeight = 0;
		for (RenderRow row : rows) {
			totalHeight += row.height();
		}
		int viewHeight = Math.max(1, transcriptBottom - transcriptTop - 4);
		int maxScrollPx = Math.max(0, totalHeight - viewHeight);
		if (toggledEntryId != NO_ENTRY) {
			view.scrollOffsetPx = offsetAfterToggle(view, rows, toggledEntryId, viewHeight, maxScrollPx);
			toggledEntryId = NO_ENTRY;
		}
		view.scrollOffsetPx = Math.max(0, Math.min(view.scrollOffsetPx, maxScrollPx));
		view.lastScrollTopPx = maxScrollPx - view.scrollOffsetPx;

		lastTranscriptLeft = panelX + 6;
		lastTranscriptRight = panelX + panelW - 6;
		lastTranscriptTop = transcriptTop;
		lastTranscriptBottom = transcriptBottom;
		toolHitBoxes.clear();

		int y = totalHeight > viewHeight
				? transcriptTop + 2 - (maxScrollPx - view.scrollOffsetPx)
				: transcriptTop + 2;

		graphics.enableScissor(lastTranscriptLeft, transcriptTop, lastTranscriptRight, transcriptBottom);
		for (RenderRow row : rows) {
			int rowH = row.height();
			int rowBottom = y + rowH;
			if (rowBottom >= transcriptTop && y <= transcriptBottom) {
				switch (row) {
					case TextRow textRow -> {
						if (textRow.card()) {
							graphics.fill(contentLeft - 3, y, lastTranscriptRight - 2, rowBottom, COLOR_ERROR_BG);
							graphics.fill(contentLeft - 3, y, contentLeft - 1, rowBottom, COLOR_ERROR_EDGE);
						}
						if (textRow.action() != RowAction.NONE) {
							ToolHitBox hit = new ToolHitBox(
									textRow.entryId(),
									textRow.action(),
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
		this.stopButton.active = running;
		this.resumeButton.active = runtime.canResume();
		this.sendButton.setMessage(Component.literal(running ? "Steer" : "Send"));

		super.extractRenderState(graphics);
	}

	private TabBarLayout tabBarLayout(int tabCount) {
		TabBarLayout layout = TabBarLayout.of(
				PADDING + 4, this.width - PADDING * 2 - 8, tabCount, runtime.activeTabIndex(), firstVisibleTab);
		this.firstVisibleTab = layout.firstVisible();
		return layout;
	}

	private void drawTabBar(GuiGraphicsExtractor graphics) {
		List<SessionTabs.Tab<SessionTab>> tabs = runtime.tabs();
		TabBarLayout layout = tabBarLayout(tabs.size());
		int top = PADDING + HEADER_HEIGHT;
		int bottom = top + TAB_BAR_HEIGHT;
		boolean hovered = mouseY >= top && mouseY < bottom;
		graphics.fill(PADDING, top, this.width - PADDING, bottom, COLOR_PANEL);
		graphics.fill(PADDING, bottom - 1, this.width - PADDING, bottom, COLOR_BORDER);

		for (TabBarLayout.Slot slot : layout.tabs()) {
			SessionTabs.Tab<SessionTab> tab = tabs.get(slot.index());
			TabBarLayout.Box box = slot.bounds();
			boolean active = tab.id() == shownTabId;
			graphics.fill(box.x(), top + 2, box.right(), bottom - 1, active ? COLOR_TAB_ACTIVE : COLOR_TAB);
			if (active) {
				graphics.fill(box.x(), bottom - 2, box.right(), bottom, COLOR_TAB_ACCENT);
			}

			boolean waiting = tab.content().transcript().pendingApproval() != null;
			String marker = waiting ? "! " : tab.content().isRunning() ? "• " : "";
			String label = marker + tab.title();
			int labelWidth = box.width() - slot.close().width() - 6;
			if (this.font.width(label) > labelWidth) {
				label = this.font.plainSubstrByWidth(label, Math.max(0, labelWidth - this.font.width("..."))) + "...";
			}
			int color = waiting ? COLOR_RETRY : active ? COLOR_HEADER_TEXT : COLOR_MUTED;
			graphics.text(this.font, label, box.x() + 4, top + 5, color, false);

			boolean overClose = hovered && slot.close().contains(mouseX);
			graphics.text(this.font, "×", slot.close().x() + 2, top + 5, overClose ? COLOR_ERROR : COLOR_MUTED, false);
		}

		if (layout.previous() != null) {
			int last = layout.tabs().getLast().index();
			drawTabButton(graphics, layout.previous(), "<",
					needsApproval(tabs.subList(0, layout.firstVisible())), hovered);
			drawTabButton(graphics, layout.next(), ">",
					needsApproval(tabs.subList(last + 1, tabs.size())), hovered);
		}
		drawTabButton(graphics, layout.add(), "+", false, hovered);
	}

	private void drawTabButton(
			GuiGraphicsExtractor graphics, TabBarLayout.Box box, String label, boolean alert, boolean barHovered) {
		int top = PADDING + HEADER_HEIGHT;
		boolean over = barHovered && box.contains(mouseX);
		graphics.fill(box.x(), top + 2, box.right(), top + TAB_BAR_HEIGHT - 1, over ? COLOR_BORDER : COLOR_TAB);
		int textX = box.x() + (box.width() - this.font.width(label)) / 2;
		graphics.text(this.font, label, textX, top + 5, alert ? COLOR_RETRY : COLOR_HEADER_TEXT, false);
	}

	private static boolean needsApproval(List<SessionTabs.Tab<SessionTab>> tabs) {
		return tabs.stream().anyMatch(tab -> tab.content().transcript().pendingApproval() != null);
	}

	private boolean clickTabBar(double x, double y) {
		int top = PADDING + HEADER_HEIGHT;
		if (y < top || y >= top + TAB_BAR_HEIGHT) {
			return false;
		}
		List<SessionTabs.Tab<SessionTab>> tabs = runtime.tabs();
		TabBarLayout.Hit hit = tabBarLayout(tabs.size()).hit(x);
		int activeIndex = runtime.activeTabIndex();
		switch (hit.target()) {
			case SELECT -> runtime.switchTab(tabs.get(hit.index()).id());
			case CLOSE -> {
				int closedId = tabs.get(hit.index()).id();
				runtime.closeTab(closedId);
				tabViews.remove(closedId);
			}
			case PREVIOUS -> runtime.switchTab(tabs.get(Math.max(0, activeIndex - 1)).id());
			case NEXT -> runtime.switchTab(tabs.get(Math.min(tabs.size() - 1, activeIndex + 1)).id());
			case ADD -> runtime.newTab();
			case NONE -> {
				return false;
			}
		}
		syncActiveTab();
		setFocused(this.inputBox);
		return true;
	}

	/** Swaps in the active tab's draft and forgets click targets that belong to the previous tab. */
	private void syncActiveTab() {
		int activeId = runtime.activeTab().id();
		if (activeId == shownTabId) {
			return;
		}
		saveDraft();
		shownTabId = activeId;
		this.inputBox.setValue(tabViews.computeIfAbsent(activeId, id -> new TabView()).draft);
		toggledEntryId = NO_ENTRY;
		toolHitBoxes.clear();
		shownApproval = null;
		this.allowButton = hide(this.allowButton);
		this.alwaysAllowButton = hide(this.alwaysAllowButton);
		this.denyButton = hide(this.denyButton);
	}

	private void saveDraft() {
		TabView view = tabViews.get(shownTabId);
		if (view != null && this.inputBox != null) {
			view.draft = this.inputBox.getValue();
		}
	}

	private static Button hide(Button button) {
		if (button != null) {
			button.setVisible(false);
			button.active = false;
		}
		return button;
	}

	private void resolveShownApproval(boolean allowed) {
		if (shownApproval != null) {
			shownApproval.resolve(allowed);
		}
	}

	/** Anything already typed goes to the model as the reason for skipping. */
	private void skipShownApproval() {
		if (shownApproval != null) {
			shownApproval.deny(this.inputBox.getValue());
			this.inputBox.setValue("");
		}
	}

	/** Just above the input, where the player is already looking, like an inline "Run this?" prompt. */
	private int bannerTop() {
		return this.height - FOOTER_HEIGHT - BANNER_HEIGHT;
	}

	/** Lists what will run above the question and buttons. Returns the top edge of the whole prompt. */
	private int drawApprovalBanner(
			GuiGraphicsExtractor graphics, TranscriptStore.PendingApproval approval, int panelX, int panelW) {
		int questionTop = bannerTop();
		int left = panelX + 4;
		int right = panelX + panelW - 4;

		List<FormattedCharSequence> lines = new ArrayList<>();
		for (String detail : approval.details()) {
			lines.addAll(this.font.split(Component.literal(detail), Math.max(40, right - left - 16)));
		}
		int room = (questionTop - TRANSCRIPT_TOP - MIN_TRANSCRIPT_HEIGHT) / TranscriptLayout.LINE_HEIGHT;
		int limit = Math.max(1, Math.min(MAX_APPROVAL_LINES, room));
		if (lines.size() > limit) {
			int hidden = lines.size() - limit + 1;
			lines = new ArrayList<>(lines.subList(0, limit - 1));
			lines.add(Component.literal("+" + hidden + " more lines. Click the tool row above to see everything.")
					.getVisualOrderText());
		}

		int top = questionTop - (lines.isEmpty() ? 0 : lines.size() * TranscriptLayout.LINE_HEIGHT + 4);
		graphics.fill(left, top, right, questionTop + BANNER_HEIGHT, COLOR_BANNER);
		graphics.fill(left, top, right, top + 1, COLOR_BANNER_EDGE);
		graphics.fill(left, top, left + 2, questionTop + BANNER_HEIGHT, COLOR_BANNER_EDGE);
		int y = top + 5;
		for (FormattedCharSequence line : lines) {
			graphics.text(this.font, line, left + 8, y, COLOR_TOOL_DETAIL, false);
			y += TranscriptLayout.LINE_HEIGHT;
		}

		String prompt = "Allow " + approval.toolName() + "?";
		int maxPromptW = Math.max(40, panelW - 192);
		graphics.text(this.font, clip(this.font, prompt, maxPromptW), left + 8, questionTop + 9, COLOR_RETRY, false);
		return top;
	}

	private static String clip(Font font, String text, int maxWidth) {
		if (font.width(text) <= maxWidth) {
			return text;
		}
		return font.plainSubstrByWidth(text, Math.max(0, maxWidth - font.width("..."))) + "...";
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
		if (event.isLeftMouse() && clickTabBar(event.x(), event.y())) {
			return true;
		}
		if (event.isLeftMouse() && isOverTranscript(event.x(), event.y())) {
			for (int i = toolHitBoxes.size() - 1; i >= 0; i--) {
				ToolHitBox hit = toolHitBoxes.get(i);
				if (hit.contains(event.y())) {
					switch (hit.action()) {
						case TOGGLE -> {
							runtime.activeTab().content().transcript().toggleExpanded(hit.entryId());
							toggledEntryId = hit.entryId();
						}
						case RESUME -> {
							runtime.resume();
							followTail();
						}
						case NONE -> {
						}
					}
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

	private static int offsetAfterToggle(TabView view, List<RenderRow> rows, long entryId, int viewHeight, int maxScrollPx) {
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
			return view.scrollOffsetPx;
		}
		return TranscriptLayout.offsetAfterToggle(
				view.scrollOffsetPx == 0, view.lastScrollTopPx, headerTop, entryBottom, viewHeight, maxScrollPx);
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (super.keyPressed(event)) {
			return true;
		}
		if (event.isConfirmation()) {
			submitInput();
			return true;
		}
		return false;
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		toggledEntryId = NO_ENTRY;
		TabView view = tabViews.get(shownTabId);
		view.scrollOffsetPx += (int) Math.round(scrollY * TranscriptLayout.LINE_HEIGHT * 2.0);
		if (view.scrollOffsetPx < 0) {
			view.scrollOffsetPx = 0;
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
		tabViews.get(shownTabId).scrollOffsetPx = 0;
		toggledEntryId = NO_ENTRY;
	}

	private void revertWorld(Supplier<UndoHistory.Outcome> action) {
		TranscriptStore store = runtime.activeTab().content().transcript();
		Thread t = new Thread(() -> {
			UndoHistory.Outcome outcome = action.get();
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
			int maxWidth,
			RowAction resumeAction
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
			if (entry.kind() == TranscriptStore.EntryKind.REASONING) {
				appendReasoningRows(result, font, entry, expanded.contains(entry.id()), detailWidth);
				continue;
			}
			if (entry.kind() == TranscriptStore.EntryKind.TOOL) {
				appendToolRows(result, font, entry, expanded.contains(entry.id()), safeWidth, detailWidth, maxImgWidth);
				continue;
			}
			if (entry.kind() == TranscriptStore.EntryKind.ERROR) {
				appendErrorRows(result, font, entry, expanded.contains(entry.id()), safeWidth, detailWidth);
				continue;
			}

			String prefix = entry.kind() == TranscriptStore.EntryKind.SYSTEM ? "• " : "";
			int color = entry.kind() == TranscriptStore.EntryKind.SYSTEM ? COLOR_SYSTEM : COLOR_ASSISTANT;

			// A streamed reply can open with blank lines, which would stack on top of the entry gap.
			String body = entry.kind() == TranscriptStore.EntryKind.ASSISTANT
					? MarkdownFormatter.toMinecraft(entry.text().stripLeading())
					: entry.text();
			for (FormattedCharSequence seq : font.split(Component.literal(prefix + body), safeWidth)) {
				result.add(new TextRow(entry.id(), RowAction.NONE, seq, color, 0));
			}
			appendImageRows(result, font, entry, maxImgWidth);
		}
		if (resumeAction == RowAction.RESUME && !entries.isEmpty()) {
			boolean afterError = entries.getLast().kind() == TranscriptStore.EntryKind.ERROR;
			String link = afterError ? "↻ Try again" : "▶ Continue";
			result.add(new GapRow(TranscriptLayout.LINK_GAP));
			result.add(new TextRow(
					NO_ENTRY, RowAction.RESUME, Component.literal(link).getVisualOrderText(), COLOR_LINK, 0));
		}
		return result;
	}

	/** The last few lines while the model is reasoning, then a "Thought for Ns" row that expands. */
	private static void appendReasoningRows(
			List<RenderRow> out, Font font, TranscriptStore.Entry entry, boolean expanded, int detailWidth) {
		String text = TranscriptLayout.reasoningText(entry.detail());
		if (entry.isStillThinking()) {
			List<FormattedCharSequence> lines = font.split(Component.literal(text), detailWidth);
			int from = Math.max(0, lines.size() - TranscriptLayout.LIVE_REASONING_LINES);
			for (FormattedCharSequence seq : lines.subList(from, lines.size())) {
				out.add(new TextRow(entry.id(), RowAction.NONE, seq, COLOR_TOOL_ARGS, DETAIL_INDENT));
			}
			return;
		}
		String header = TranscriptLayout.thoughtHeader(entry, expanded);
		RowAction action = text.isEmpty() ? RowAction.NONE : RowAction.TOGGLE;
		out.add(new TextRow(entry.id(), action, Component.literal(header).getVisualOrderText(), COLOR_MUTED, 0));
		if (expanded && !text.isEmpty()) {
			appendDetailRows(out, font, entry.id(), text, COLOR_TOOL_ARGS, detailWidth);
		}
	}

	/** A tinted card: the plain-language message, then a toggle for the technical detail when there is one. */
	private static void appendErrorRows(
			List<RenderRow> out,
			Font font,
			TranscriptStore.Entry entry,
			boolean expanded,
			int width,
			int detailWidth
	) {
		int textWidth = Math.max(40, width - 4);
		for (FormattedCharSequence seq : font.split(Component.literal("✕ " + entry.text()), textWidth)) {
			out.add(new TextRow(entry.id(), RowAction.NONE, seq, COLOR_ERROR, 2, true));
		}
		if (entry.detail().isEmpty()) {
			return;
		}
		String toggle = expanded ? "▾ Hide details" : "▸ Details";
		out.add(new TextRow(
				entry.id(), RowAction.TOGGLE, Component.literal(toggle).getVisualOrderText(), COLOR_MUTED, 2, true));
		if (expanded) {
			for (String rawLine : entry.detail().split("\\R", -1)) {
				String line = rawLine.isEmpty() ? " " : rawLine;
				for (FormattedCharSequence seq : font.split(Component.literal(line), detailWidth)) {
					out.add(new TextRow(entry.id(), RowAction.NONE, seq, COLOR_TOOL_ARGS, DETAIL_INDENT, true));
				}
			}
		}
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
		out.add(new TextRow(entry.id(), RowAction.TOGGLE, Component.literal(header).getVisualOrderText(), color, 0));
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
				out.add(new TextRow(entryId, RowAction.NONE, seq, color, DETAIL_INDENT));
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
						RowAction.NONE,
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

	/** What clicking a row does. */
	private enum RowAction {
		NONE,
		/** Expand or collapse the row's entry. */
		TOGGLE,
		/** Continue the stopped or failed run. */
		RESUME
	}

	/** @param card whether the row sits on an error card's tinted background */
	private record TextRow(
			long entryId, RowAction action, FormattedCharSequence text, int color, int indent, boolean card)
			implements RenderRow {
		TextRow(long entryId, RowAction action, FormattedCharSequence text, int color, int indent) {
			this(entryId, action, text, color, indent, false);
		}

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

	/** What the screen remembers per tab while it is open. */
	private static final class TabView {
		int scrollOffsetPx;
		int lastScrollTopPx;
		String draft = "";
	}

	private record ToolHitBox(long entryId, RowAction action, int top, int bottom) {
		boolean contains(double y) {
			return y >= top && y < bottom;
		}
	}
}
