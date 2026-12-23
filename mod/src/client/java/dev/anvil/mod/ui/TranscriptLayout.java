package dev.anvil.mod.ui;

/**
 * Client-independent layout rules for the transcript in {@link AnvilScreen}.
 */
public final class TranscriptLayout {

	private TranscriptLayout() {}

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
