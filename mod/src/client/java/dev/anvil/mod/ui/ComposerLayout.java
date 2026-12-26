package dev.anvil.mod.ui;

/**
 * Vertical budget for everything under the transcript: approval prompt, queued messages, prompt box and
 * buttons.
 * Client-independent, so small windows and large GUI scales can be tested.
 */
public final class ComposerLayout {

	public static final int MAX_INPUT_LINES = 6;
	public static final int BANNER_HEIGHT = 26;
	/** Line height of the vanilla multi-line edit widget. */
	private static final int INPUT_LINE_HEIGHT = 9;
	private static final int INPUT_PADDING = 8;
	private static final int MIN_INPUT_HEIGHT = 18;
	private static final int MAX_APPROVAL_LINES = 10;
	private static final int MAX_QUEUE_ROWS = 4;
	private static final int QUEUE_PADDING = 3;
	/** Transcript that stays visible above a long approval prompt or draft. */
	private static final int MIN_TRANSCRIPT_HEIGHT = 44;
	/** Distance from the bottom of the window to the top of the button row. */
	private static final int BUTTONS_FROM_BOTTOM = 34;
	private static final int GAP = 6;
	private static final int ARROW_SIZE = 18;
	private static final int PICKER_PADDING = 10;

	private ComposerLayout() {}

	/**
	 * @param bannerTop top of the approval question row, which is {@link #BANNER_HEIGHT} tall
	 * @param approvalTop top of the whole approval prompt, including the lines listing what will run
	 */
	public record Plan(
			int buttonsY,
			int inputY,
			int inputHeight,
			int bannerTop,
			int approvalLines,
			int approvalTop,
			int queueTop,
			int queueRows,
			int transcriptBottom
	) {}

	/**
	 * @param inputLines wrapped lines in the draft
	 * @param approvalLines wrapped lines describing the pending call, or -1 when nothing needs approval
	 * @param queued follow-ups waiting to be delivered
	 */
	public static Plan plan(int screenHeight, int transcriptTop, int inputLines, int approvalLines, int queued) {
		int buttonsY = screenHeight - BUTTONS_FROM_BOTTOM;
		int inputBottom = buttonsY - GAP;
		boolean approval = approvalLines >= 0;

		// Space beyond a one-line box that everything else can share without squeezing the transcript away.
		int spare = inputBottom - MIN_INPUT_HEIGHT - GAP - transcriptTop - MIN_TRANSCRIPT_HEIGHT
				- (approval ? BANNER_HEIGHT : 0);
		// One queued row is reserved first, so a waiting message is never invisible.
		int queueRows = Math.min(1, queued);
		spare -= queueRows * (TranscriptLayout.LINE_HEIGHT + QUEUE_PADDING);

		int shownApproval = 0;
		if (approval && approvalLines > 0) {
			int room = (spare - 4) / TranscriptLayout.LINE_HEIGHT;
			shownApproval = Math.min(approvalLines, Math.max(1, Math.min(MAX_APPROVAL_LINES, room)));
			spare -= shownApproval * TranscriptLayout.LINE_HEIGHT + 4;
		}

		int wanted = Math.max(1, Math.min(MAX_INPUT_LINES, inputLines));
		int extra = Math.max(0, Math.min(wanted - 1, spare / INPUT_LINE_HEIGHT));
		int inputHeight = Math.max(MIN_INPUT_HEIGHT, (1 + extra) * INPUT_LINE_HEIGHT + INPUT_PADDING);
		int inputY = inputBottom - inputHeight;
		spare -= extra * INPUT_LINE_HEIGHT;

		if (queueRows > 0) {
			int more = Math.min(queued, MAX_QUEUE_ROWS) - queueRows;
			queueRows += Math.max(0, Math.min(more, spare / TranscriptLayout.LINE_HEIGHT));
		}
		int queueTop = queueRows == 0 ? inputY : inputY - queueRows * TranscriptLayout.LINE_HEIGHT - QUEUE_PADDING;

		int bannerTop = queueTop - GAP - BANNER_HEIGHT;
		int approvalTop = bannerTop - (shownApproval == 0 ? 0 : shownApproval * TranscriptLayout.LINE_HEIGHT + 4);
		int transcriptBottom = approval ? approvalTop - 2 : queueTop - GAP;
		return new Plan(
				buttonsY, inputY, inputHeight, bannerTop, shownApproval, approvalTop, queueTop, queueRows,
				transcriptBottom);
	}

	/** What the arrow button does when pressed. */
	public enum SendAction { SEND, QUEUE, STOP, DISABLED }

	public static SendAction sendAction(boolean running, boolean blankDraft, boolean awaitingSetup) {
		if (awaitingSetup) {
			return SendAction.DISABLED;
		}
		if (running) {
			return blankDraft ? SendAction.STOP : SendAction.QUEUE;
		}
		return blankDraft ? SendAction.DISABLED : SendAction.SEND;
	}

	/** Horizontal bounds of the row under the prompt box; its top is {@link Plan#buttonsY}. */
	public record Toolbar(int pickerX, int pickerWidth, int arrowX, int arrowSize) {}

	/**
	 * The model picker at the left and the square arrow button at the right. A long picker label is cut
	 * short rather than allowed under the arrow.
	 *
	 * @param pickerLabelWidth width of the picker's text, without the button's padding
	 */
	public static Toolbar toolbar(int left, int width, int pickerLabelWidth) {
		int room = Math.max(0, width - ARROW_SIZE - GAP);
		return new Toolbar(
				left, Math.min(pickerLabelWidth + PICKER_PADDING, room), left + width - ARROW_SIZE, ARROW_SIZE);
	}
}
