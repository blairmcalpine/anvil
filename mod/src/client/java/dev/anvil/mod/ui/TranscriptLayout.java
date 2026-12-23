package dev.anvil.mod.ui;

/**
 * Client-independent layout rules for the transcript in {@link AnvilScreen}.
 */
public final class TranscriptLayout {

	public static final int LINE_HEIGHT = 11;
	public static final int BUBBLE_PADDING_X = 7;
	public static final int BUBBLE_PADDING_Y = 5;

	private static final int BUBBLE_MAX_WIDTH_PERCENT = 72;
	/** The part of {@link #LINE_HEIGHT} below the glyphs, trimmed so bubble padding looks even. */
	private static final int LINE_LEADING = 2;
	private static final int TURN_GAP = 8;
	private static final int BLOCK_GAP = 4;

	private TranscriptLayout() {}

	/** Placement of a player message bubble. {@code textY} is relative to the top of the bubble. */
	public record Bubble(int x, int width, int height, int textX, int textY) {}

	/** Width at which to wrap player message text so its bubble stays within its share of the transcript. */
	public static int bubbleWrapWidth(int contentWidthPx) {
		return Math.max(1, contentWidthPx * BUBBLE_MAX_WIDTH_PERCENT / 100 - BUBBLE_PADDING_X * 2);
	}

	/**
	 * Right-aligns a bubble that hugs its wrapped text.
	 *
	 * @param contentLeftPx left edge of the transcript content
	 * @param longestLinePx width of the widest wrapped line
	 */
	public static Bubble userBubble(int contentLeftPx, int contentWidthPx, int longestLinePx, int lineCount) {
		int width = Math.min(longestLinePx, bubbleWrapWidth(contentWidthPx)) + BUBBLE_PADDING_X * 2;
		int height = lineCount * LINE_HEIGHT - LINE_LEADING + BUBBLE_PADDING_Y * 2;
		int x = contentLeftPx + contentWidthPx - width;
		return new Bubble(x, width, height, x + BUBBLE_PADDING_X, BUBBLE_PADDING_Y);
	}

	/**
	 * Vertical space above an entry. Player turns get the most room, assistant prose a little, and runs of
	 * tool and status rows stay compact.
	 *
	 * @param previous kind of the entry above, or {@code null} for the first entry
	 */
	public static int gapBetween(TranscriptStore.EntryKind previous, TranscriptStore.EntryKind next) {
		if (previous == null) {
			return 0;
		}
		if (previous == TranscriptStore.EntryKind.USER || next == TranscriptStore.EntryKind.USER) {
			return TURN_GAP;
		}
		if (previous == TranscriptStore.EntryKind.ASSISTANT || next == TranscriptStore.EntryKind.ASSISTANT) {
			return BLOCK_GAP;
		}
		return 0;
	}

	/**
	 * The single compact row shown for a tool entry, collapsed or expanded. Never includes result text.
	 */
	public static String toolHeader(TranscriptStore.Entry entry, boolean expanded) {
		TranscriptStore.ToolCall call = entry.tool();
		StringBuilder header = new StringBuilder(expanded ? "▾ " : "▸ ").append(entry.text());
		switch (call.status()) {
			case RUNNING -> header.append(" · running...");
			case OK -> header.append(" · ok · ").append(call.durationMs()).append("ms");
			case ERROR -> header.append(" · error · ").append(call.durationMs()).append("ms");
		}
		if (!entry.images().isEmpty()) {
			header.append(" · ").append(entry.images().size()).append(" img");
		}
		return header.toString();
	}

	/**
	 * Picks the distance-from-bottom scroll offset after a tool entry was expanded or collapsed. A view
	 * following the tail keeps following if that leaves the header visible. Otherwise the header stays
	 * put, scrolling down only as far as needed to reveal the entry without passing its header.
	 *
	 * @param followingTail whether the view was at the bottom before the toggle
	 * @param scrollTopPx distance scrolled from the top before the toggle
	 * @param headerTopPx top of the toggled header within the new content
	 * @param entryBottomPx bottom of the toggled entry within the new content
	 */
	public static int offsetAfterToggle(
			boolean followingTail,
			int scrollTopPx,
			int headerTopPx,
			int entryBottomPx,
			int viewHeightPx,
			int maxScrollPx
	) {
		if (followingTail && headerTopPx >= maxScrollPx) {
			return 0;
		}
		int revealTopPx = Math.min(headerTopPx, entryBottomPx - viewHeightPx);
		int targetTopPx = Math.max(scrollTopPx, revealTopPx);
		return Math.max(0, Math.min(maxScrollPx, maxScrollPx - targetTopPx));
	}
}
