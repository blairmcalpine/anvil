package dev.anvil.mod.ui;

import com.mojang.blaze3d.platform.InputConstants;

import dev.anvil.mod.bridge.AnvilRuntime;
import dev.anvil.mod.bridge.SessionTab;
import dev.anvil.mod.bridge.UndoHistory;
import dev.anvil.mod.ui.TranscriptRows.BubbleRow;
import dev.anvil.mod.ui.TranscriptRows.ChipRow;
import dev.anvil.mod.ui.TranscriptRows.GapRow;
import dev.anvil.mod.ui.TranscriptRows.ImageRow;
import dev.anvil.mod.ui.TranscriptRows.ImageSlot;
import dev.anvil.mod.ui.TranscriptRows.RenderRow;
import dev.anvil.mod.ui.TranscriptRows.RowAction;
import dev.anvil.mod.ui.TranscriptRows.TextRow;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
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
	private static final int HEADER_BUTTON_SIZE = 18;
	private static final int HEADER_BUTTON_GAP = 2;
	private static final int IMAGE_INDENT = 18;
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
	private static final int COLOR_TOOL_HOVER = 0x33FFFFFF;
	private static final int COLOR_TOOL_DETAIL = 0xFFCBD5E1;
	private static final int COLOR_RETRY = 0xFFFDE047;
	private static final int COLOR_ERROR = 0xFFF87171;
	private static final int COLOR_ERROR_BG = 0x332A0F12;
	private static final int COLOR_ERROR_EDGE = 0xFFB91C1C;
	private static final int COLOR_LINK = 0xFF60A5FA;
	private static final int COLOR_BANNER = 0xF02A2414;
	private static final int COLOR_BANNER_EDGE = 0xFFCA8A04;
	private static final int COLOR_TAB = 0xFF252B34;
	private static final int COLOR_TAB_ACTIVE = 0xFF1E3A4F;
	private static final int COLOR_TAB_ACCENT = 0xFF60A5FA;

	private final AnvilRuntime runtime;
	/** The key that opens Anvil, which also closes it. */
	private final KeyMapping toggleKey;
	private int shownTabId = NO_TAB;
	private int firstVisibleTab = 0;
	private TranscriptStore.PendingApproval shownApproval;
	/** First line of a long approval prompt that is in view. */
	private int approvalScroll;
	private int approvalTop;
	private int approvalBottom;
	private PromptBox prompt;
	private final QueuedMessagesPanel queuedPanel = new QueuedMessagesPanel();
	private final CopyChip copyChip = new CopyChip();
	private TranscriptRows transcriptRows;
	private Button actionButton;
	private Button undoButton;
	private Button redoButton;
	/** Left edge of the header buttons, which the context size is drawn up against. */
	private int headerButtonsLeft;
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
	private final Map<Button, String> tooltips = new HashMap<>();

	public AnvilScreen(AnvilRuntime runtime, KeyMapping toggleKey) {
		super(Minecraft.getInstance(), Minecraft.getInstance().font, Component.literal("Anvil"));
		this.runtime = runtime;
		this.toggleKey = toggleKey;
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	protected void init() {
		int panelX = PADDING;
		int panelW = this.width - PADDING * 2;
		ComposerLayout.Plan plan = ComposerLayout.plan(this.height, TRANSCRIPT_TOP, 1, -1, 0);
		// The window or font may have changed, so wrap from scratch.
		this.transcriptRows = new TranscriptRows();
		this.tooltips.clear();

		this.prompt = new PromptBox(this.font, panelX + 6, plan.inputY(), panelW - 12, plan.inputHeight(),
				Component.literal("Ask Anvil (Shift+Enter: new line, Esc: close)"));
		this.prompt.onChange(text -> {
			ui().setDraft(text);
			ui().history().edited(text);
		});
		addRenderableWidget(this.prompt.widget());
		this.shownTabId = NO_TAB;
		syncActiveTab();
		setInitialFocus(this.prompt.widget());
		addHeaderButtons(panelX + panelW);
		addToolbar(panelX + 6, panelW - 12, plan.buttonsY());

		int bannerButtonY = plan.bannerTop() + 4;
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
		updateButtons();
	}

	/** Undo, redo and settings, in from the right edge of the header. */
	private void addHeaderButtons(int panelRight) {
		int step = HEADER_BUTTON_SIZE + HEADER_BUTTON_GAP;
		int y = PADDING + 3;
		int settingsX = panelRight - 4 - HEADER_BUTTON_SIZE;
		this.headerButtonsLeft = settingsX - step * 2;
		this.undoButton = addRenderableWidget(Button.builder(Component.literal("↶"), b -> revertWorld(runtime::undo))
				.bounds(this.headerButtonsLeft, y, HEADER_BUTTON_SIZE, HEADER_BUTTON_SIZE).build());
		this.redoButton = addRenderableWidget(Button.builder(Component.literal("↷"), b -> revertWorld(runtime::redo))
				.bounds(settingsX - step, y, HEADER_BUTTON_SIZE, HEADER_BUTTON_SIZE).build());
		Button settings = addRenderableWidget(Button.builder(Component.literal("⚙"), b -> openSettings())
				.bounds(settingsX, y, HEADER_BUTTON_SIZE, HEADER_BUTTON_SIZE).build());
		settings.setTooltip(Tooltip.create(Component.literal("Settings")));
	}

	/** The model picker and the send or stop button, under the prompt box. */
	private void addToolbar(int left, int width, int y) {
		Button picker = ModelScreen.headerButton(this.font, left, y, width - 24, runtime, this);
		ComposerLayout.Toolbar toolbar = ComposerLayout.toolbar(left, width, this.font.width(picker.getMessage()));
		picker.setX(toolbar.pickerX());
		picker.setWidth(toolbar.pickerWidth());
		addRenderableWidget(picker);
		this.actionButton = addRenderableWidget(Button.builder(Component.literal("↑"), b -> pressAction())
				.bounds(toolbar.arrowX(), y, toolbar.arrowSize(), toolbar.arrowSize()).build());
	}

	/** Keeps the action, undo and redo buttons in step with what the tabs are doing. */
	private void updateButtons() {
		ComposerLayout.SendAction action = sendAction();
		this.actionButton.active = action != ComposerLayout.SendAction.DISABLED;
		this.actionButton.setMessage(Component.literal(action == ComposerLayout.SendAction.STOP ? "■" : "↑"));
		setTooltip(this.actionButton, switch (action) {
			case SEND -> "Send";
			case QUEUE -> "Queue message";
			case STOP -> "Stop";
			case DISABLED -> awaitingSetup() ? "Add an API key first" : "Type a message to send";
		});

		boolean anyRunning = runtime.isAnyRunning();
		this.undoButton.active = !anyRunning && runtime.canUndo();
		this.redoButton.active = !anyRunning && runtime.canRedo();
		setTooltip(this.undoButton, anyRunning ? "Stop all runs to undo" : "Undo last world change");
		setTooltip(this.redoButton, anyRunning ? "Stop all runs to redo" : "Redo");
	}

	/** Replaces a tooltip only when its text changes, because a new one restarts the hover delay. */
	private void setTooltip(Button button, String text) {
		if (!text.equals(this.tooltips.get(button))) {
			this.tooltips.put(button, text);
			button.setTooltip(Tooltip.create(Component.literal(text)));
		}
	}

	private ComposerLayout.SendAction sendAction() {
		return ComposerLayout.sendAction(runtime.isRunning(), this.prompt.value().isBlank(), awaitingSetup());
	}

	/** The setup prompt is on screen, so there is no key to send anything with yet. */
	private boolean awaitingSetup() {
		return runtime.needsApiKey() && Welcome.isShown(
				runtime.activeTab().content().transcript().snapshotEntries(),
				runtime.isRunning(),
				runtime.canResume());
	}

	private void pressAction() {
		switch (sendAction()) {
			case STOP -> runtime.stop();
			case SEND, QUEUE -> submitInput();
			case DISABLED -> {
			}
		}
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		int panelX = PADDING;
		int panelY = PADDING;
		int panelW = this.width - PADDING * 2;
		int panelH = this.height - PADDING * 2;
		syncActiveTab();
		TranscriptStore store = runtime.activeTab().content().transcript();

		graphics.fill(panelX, panelY, panelX + panelW, panelY + panelH, COLOR_BG);
		graphics.fill(panelX, panelY, panelX + panelW, panelY + HEADER_HEIGHT, COLOR_PANEL);
		graphics.fill(panelX, panelY + HEADER_HEIGHT - 1, panelX + panelW, panelY + HEADER_HEIGHT, COLOR_BORDER);

		// Header: title + context size. What the agent is doing lives at the bottom of the transcript.
		graphics.text(this.font, "Anvil", panelX + 8, panelY + 8, COLOR_HEADER_TEXT, false);
		int tokens = store.estimatedTokens();
		if (tokens > 0) {
			String meta = TranscriptLayout.contextLabel(tokens, runtime.contextTokenBudget());
			graphics.text(this.font, meta, this.headerButtonsLeft - 6 - this.font.width(meta), panelY + 8,
					COLOR_MUTED, false);
		}

		drawTabBar(graphics);

		TranscriptStore.PendingApproval approval = store.pendingApproval();
		if (approval != this.shownApproval) {
			this.approvalScroll = 0;
		}
		this.shownApproval = approval;
		boolean hasApproval = approval != null;
		this.allowButton.setVisible(hasApproval);
		this.allowButton.active = hasApproval;
		boolean offerAlways = hasApproval && !approval.always().isEmpty();
		this.alwaysAllowButton.setVisible(offerAlways);
		this.alwaysAllowButton.active = offerAlways;
		this.denyButton.setVisible(hasApproval);
		this.denyButton.active = hasApproval;

		ui().queue().mergeReturned(this.prompt.value()).ifPresent(this.prompt::setValue);
		List<MessageQueue.Queued> queued = ui().queue().pending();
		List<FormattedCharSequence> approvalLines = hasApproval ? approvalLines(approval, panelW) : List.of();
		ComposerLayout.Plan plan = ComposerLayout.plan(
				this.height,
				TRANSCRIPT_TOP,
				this.prompt.lineCount(),
				hasApproval ? approvalLines.size() : -1,
				queued.size());
		this.prompt.setBounds(plan.inputY(), plan.inputHeight());
		this.allowButton.setY(plan.bannerTop() + 4);
		this.alwaysAllowButton.setY(plan.bannerTop() + 4);
		this.denyButton.setY(plan.bannerTop() + 4);
		int transcriptTop = TRANSCRIPT_TOP;
		int transcriptBottom = plan.transcriptBottom();
		if (hasApproval) {
			drawApprovalBanner(graphics, approval, approvalLines, plan, panelX, panelW);
		}
		this.queuedPanel.draw(graphics, this.font, queued, plan.queueRows(), panelX + 8, panelX + panelW - 6,
				plan.queueTop(), mouseX, mouseY);
		int contentLeft = panelX + 8;
		int transcriptWidth = panelW - 16;

		// Build wrapped rows (text + inline images) from transcript entries.
		// Read once, so the live reasoning row and the activity row agree.
		TranscriptStore.Activity activity = store.activity();
		long nowMs = System.currentTimeMillis();
		List<TranscriptStore.Entry> entries = store.snapshotEntries();
		Set<Long> expanded = store.snapshotExpanded();
		boolean running = runtime.isRunning();
		RowAction resumeAction = !running && runtime.canResume() ? RowAction.RESUME : RowAction.NONE;

		List<RenderRow> rows = this.transcriptRows.build(
				this.font, entries, expanded, contentLeft, transcriptWidth, resumeAction, activity, nowMs);
		if (Welcome.isShown(entries, running, runtime.canResume())) {
			rows.addAll(TranscriptRows.welcome(this.font, transcriptWidth, runtime.needsApiKey()));
		}
		String activityLine = TranscriptLayout.activityLine(activity, nowMs);
		if (!activityLine.isEmpty() && TranscriptLayout.showsActivityRow(activity, entries)) {
			boolean retry = activity.kind() == TranscriptStore.ActivityKind.RETRYING
					|| activity.kind() == TranscriptStore.ActivityKind.AWAITING_RETRY;
			int color = retry ? COLOR_RETRY : COLOR_MUTED;
			rows.add(new GapRow(TranscriptLayout.activityGap(entries.isEmpty() ? null : entries.getLast().kind())));
			String clipped = ScreenText.clip(this.font, activityLine, transcriptWidth);
			rows.add(new TextRow(NO_ENTRY, RowAction.NONE, Component.literal(clipped).getVisualOrderText(), color, 0));
		}
		int totalHeight = 0;
		for (RenderRow row : rows) {
			totalHeight += row.height();
		}
		int viewHeight = Math.max(1, transcriptBottom - transcriptTop - 4);
		int maxScrollPx = Math.max(0, totalHeight - viewHeight);
		ScrollPosition scroll = ui().scroll();
		// Read before resolving, which moves a following view to the new tail.
		boolean wasFollowing = scroll.isFollowing();
		int wasTopPx = scroll.top();
		scroll.resolve(maxScrollPx);
		if (toggledEntryId != NO_ENTRY) {
			revealToggled(scroll, rows, toggledEntryId, wasFollowing, wasTopPx, viewHeight, maxScrollPx);
			toggledEntryId = NO_ENTRY;
		}
		int scrollTopPx = scroll.top();

		lastTranscriptLeft = panelX + 6;
		lastTranscriptRight = panelX + panelW - 6;
		lastTranscriptTop = transcriptTop;
		lastTranscriptBottom = transcriptBottom;
		toolHitBoxes.clear();

		int y = transcriptTop + 2 - scrollTopPx;

		graphics.enableScissor(lastTranscriptLeft, transcriptTop, lastTranscriptRight, transcriptBottom);
		long runningId = NO_ENTRY;
		int runningTop = 0;
		long hoveredId = NO_ENTRY;
		int hoveredTop = 0;
		for (RenderRow row : rows) {
			int rowH = row.height();
			int rowBottom = y + rowH;
			if (row.entryId() != runningId) {
				runningId = row.entryId();
				runningTop = y;
			}
			if (isOverTranscript(mouseX, mouseY) && mouseY >= y && mouseY < rowBottom) {
				hoveredId = runningId;
				// Stays in view while the top of a long reply is scrolled off.
				hoveredTop = Math.max(transcriptTop + 2, runningTop);
			}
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
					case ChipRow chip -> {
						ToolHitBox hit = new ToolHitBox(
								chip.entryId(),
								chip.action(),
								Math.max(transcriptTop, y),
								Math.min(transcriptBottom, rowBottom - 3));
						toolHitBoxes.add(hit);
						boolean over = isOverTranscript(mouseX, mouseY) && hit.contains(mouseY);
						graphics.fill(contentLeft, y, contentLeft + chip.width(), rowBottom - 3,
								over ? COLOR_TAB_ACTIVE : COLOR_TAB);
						graphics.text(this.font, chip.text(), contentLeft + 7, y + 4, COLOR_LINK, false);
					}
					case GapRow gap -> {
					}
					case TranscriptRows.LiveThoughtSlot slot -> {
					}
					case ImageSlot slot -> {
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
		drawCopyChip(graphics, entries, hoveredId, hoveredTop);
		graphics.disableScissor();

		updateButtons();

		super.extractRenderState(graphics);
	}

	private void drawCopyChip(
			GuiGraphicsExtractor graphics, List<TranscriptStore.Entry> entries, long hoveredId, int hoveredTop) {
		this.copyChip.reset();
		entries.stream()
				.filter(entry -> entry.id() == hoveredId)
				.findFirst()
				.flatMap(TranscriptLayout::copyText)
				.ifPresent(text -> this.copyChip.draw(
						graphics, this.font, hoveredId, text, lastTranscriptRight - 2, hoveredTop, mouseX, mouseY));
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
			}
			case PREVIOUS -> runtime.switchTab(tabs.get(Math.max(0, activeIndex - 1)).id());
			case NEXT -> runtime.switchTab(tabs.get(Math.min(tabs.size() - 1, activeIndex + 1)).id());
			case ADD -> runtime.newTab();
			case NONE -> {
				return false;
			}
		}
		syncActiveTab();
		setFocused(this.prompt.widget());
		return true;
	}

	/** Swaps in the active tab's draft and forgets click targets that belong to the previous tab. */
	private void syncActiveTab() {
		int activeId = runtime.activeTab().id();
		if (activeId == shownTabId) {
			return;
		}
		shownTabId = activeId;
		this.prompt.setValue(ui().draft());
		toggledEntryId = NO_ENTRY;
		toolHitBoxes.clear();
		queuedPanel.clear();
		shownApproval = null;
		this.allowButton = hide(this.allowButton);
		this.alwaysAllowButton = hide(this.alwaysAllowButton);
		this.denyButton = hide(this.denyButton);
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
			shownApproval.deny(ui().draft());
			this.prompt.setValue("");
			ui().setDraft("");
		}
	}

	private List<FormattedCharSequence> approvalLines(TranscriptStore.PendingApproval approval, int panelW) {
		List<FormattedCharSequence> lines = new ArrayList<>();
		for (String detail : approval.details()) {
			lines.addAll(this.font.split(Component.literal(detail), Math.max(40, panelW - 24)));
		}
		return lines;
	}

	/** Lists what will run above the question and buttons, just above where the player is typing. */
	private void drawApprovalBanner(
			GuiGraphicsExtractor graphics,
			TranscriptStore.PendingApproval approval,
			List<FormattedCharSequence> lines,
			ComposerLayout.Plan plan,
			int panelX,
			int panelW
	) {
		int questionTop = plan.bannerTop();
		int questionBottom = questionTop + ComposerLayout.BANNER_HEIGHT;
		int left = panelX + 4;
		int right = panelX + panelW - 4;

		int total = lines.size();
		int shown = Math.min(total, plan.approvalLines());
		this.approvalScroll = Math.max(0, Math.min(this.approvalScroll, total - shown));
		lines = lines.subList(this.approvalScroll, this.approvalScroll + shown);

		int top = plan.approvalTop();
		this.approvalTop = top;
		this.approvalBottom = questionBottom;
		graphics.fill(left, top, right, questionBottom, COLOR_BANNER);
		graphics.fill(left, top, right, top + 1, COLOR_BANNER_EDGE);
		graphics.fill(left, top, left + 2, questionBottom, COLOR_BANNER_EDGE);
		int y = top + 5;
		for (FormattedCharSequence line : lines) {
			graphics.text(this.font, line, left + 8, y, COLOR_TOOL_DETAIL, false);
			y += TranscriptLayout.LINE_HEIGHT;
		}

		String question = "Allow " + approval.toolName() + "?";
		int maxQuestionW = Math.max(40, panelW - 192);
		boolean scrolls = shown < total;
		graphics.text(this.font, ScreenText.clip(this.font, question, maxQuestionW), left + 8,
				questionTop + (scrolls ? 4 : 9), COLOR_RETRY, false);
		if (scrolls) {
			String range = TranscriptLayout.scrollRange(this.approvalScroll, shown, total);
			graphics.text(this.font, ScreenText.clip(this.font, range, maxQuestionW), left + 8, questionTop + 15,
					COLOR_TOOL_DETAIL, false);
		}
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
		if (event.isLeftMouse() && clickQueued(event.x(), event.y())) {
			return true;
		}
		if (event.isLeftMouse() && isOverTranscript(event.x(), event.y())) {
			if (this.copyChip.click(event.x(), event.y())) {
				return true;
			}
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
						case EXAMPLE -> {
							this.prompt.setValue(Welcome.EXAMPLES.get((int) hit.entryId()));
							setFocused(this.prompt.widget());
						}
						case SETTINGS -> Minecraft.getInstance().gui.setScreen(new ModelScreen(runtime, this));
						case NONE -> {
						}
					}
					return true;
				}
			}
		}
		// Sending turns the button into Stop, so the second half of a double click must not reach it.
		if (doubleClick && this.actionButton.isMouseOver(event.x(), event.y())) {
			return true;
		}
		boolean handled = super.mouseClicked(event, doubleClick);
		// A clicked button must not keep the keyboard, or the next thing typed goes nowhere.
		if (handled && getFocused() instanceof Button && Minecraft.getInstance().gui.screen() == this) {
			setFocused(this.prompt.widget());
		}
		return handled;
	}

	private boolean clickQueued(double x, double y) {
		QueuedMessagesPanel.Hit hit = this.queuedPanel.hit(x, y).orElse(null);
		if (hit == null) {
			return false;
		}
		runtime.withdraw(hit.id()).ifPresent(message -> {
			if (hit.action() == QueuedMessagesPanel.Action.EDIT) {
				String draft = this.prompt.value();
				this.prompt.setValue(draft.isBlank() ? message : message + "\n\n" + draft);
				setFocused(this.prompt.widget());
			}
		});
		return true;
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

	private static void revealToggled(
			ScrollPosition scroll,
			List<RenderRow> rows,
			long entryId,
			boolean wasFollowing,
			int wasTopPx,
			int viewHeight,
			int maxScrollPx
	) {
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
			return;
		}
		scroll.setOffsetFromBottom(TranscriptLayout.offsetAfterToggle(
				wasFollowing, wasTopPx, headerTop, entryBottom, viewHeight, maxScrollPx));
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (closesScreen(event)) {
			onClose();
			return true;
		}
		// Before the widget sees it, which would insert a new line.
		if (getFocused() == this.prompt.widget() && PromptBox.isSend(event)) {
			submitInput();
			return true;
		}
		if (getFocused() == this.prompt.widget() && this.prompt.recall(event, ui().history())) {
			return true;
		}
		if (super.keyPressed(event)) {
			return true;
		}
		if (PromptBox.isSend(event)) {
			submitInput();
			return true;
		}
		return false;
	}

	private boolean closesScreen(KeyEvent event) {
		boolean matches = !this.toggleKey.isUnbound() && this.toggleKey.matches(event);
		boolean typing = getFocused() == this.prompt.widget();
		boolean functionKey = event.key() >= InputConstants.KEY_F1 && event.key() <= InputConstants.KEY_F12;
		return ToggleKey.closes(matches, event.hasControlDownWithQuirk(), typing, functionKey);
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		if (this.prompt.widget().isMouseOver(mouseX, mouseY)) {
			return this.prompt.widget().mouseScrolled(mouseX, mouseY, scrollX, scrollY);
		}
		if (this.shownApproval != null && mouseY >= this.approvalTop && mouseY < this.approvalBottom) {
			// Clamped when drawn, where the number of lines is known.
			this.approvalScroll -= (int) Math.signum(scrollY) * 3;
			return true;
		}
		toggledEntryId = NO_ENTRY;
		ui().scroll().scrollBy(-(int) Math.round(scrollY * TranscriptLayout.LINE_HEIGHT * 2.0));
		return true;
	}

	private void openSettings() {
		Minecraft.getInstance().gui.setScreen(new AnvilSettingsScreen(runtime, this));
	}

	private void submitInput() {
		String value = this.prompt.value().strip();
		// While the setup prompt is on screen, keep the message until there is a key to send it with.
		if (value.isEmpty() || awaitingSetup()) {
			return;
		}
		ui().history().add(value);
		this.prompt.setValue("");
		if (runtime.isRunning()) {
			runtime.steer(value);
		} else {
			runtime.ask(value);
		}
		followTail();
	}

	private TabUiState ui() {
		return runtime.activeTab().content().ui();
	}

	private void followTail() {
		ui().scroll().follow();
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

	private record ToolHitBox(long entryId, RowAction action, int top, int bottom) {
		boolean contains(double y) {
			return y >= top && y < bottom;
		}
	}
}
