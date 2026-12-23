package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import static dev.anvil.mod.ui.TranscriptStore.EntryKind.ASSISTANT;
import static dev.anvil.mod.ui.TranscriptStore.EntryKind.ERROR;
import static dev.anvil.mod.ui.TranscriptStore.EntryKind.SYSTEM;
import static dev.anvil.mod.ui.TranscriptStore.EntryKind.TOOL;
import static dev.anvil.mod.ui.TranscriptStore.EntryKind.USER;
import static org.junit.jupiter.api.Assertions.assertEquals;

class TranscriptBubbleLayoutTest {

	@Test
	void wrapWidthLeavesRoomForPaddingWithinTheBubbleShare() {
		// 72% of 400 is 288, less 7px padding on each side.
		assertEquals(274, TranscriptLayout.bubbleWrapWidth(400));
		assertEquals(1, TranscriptLayout.bubbleWrapWidth(10));
	}

	@Test
	void shortMessageHugsTextAgainstTheRightEdge() {
		TranscriptLayout.Bubble bubble = TranscriptLayout.userBubble(18, 400, 30, 1);

		assertEquals(new TranscriptLayout.Bubble(374, 44, 19, 381, 5), bubble);
		assertEquals(18 + 400, bubble.x() + bubble.width());
	}

	@Test
	void wrappedMessageStopsAtMaxWidthAndGrowsByWholeLines() {
		TranscriptLayout.Bubble bubble = TranscriptLayout.userBubble(18, 400, 274, 3);

		assertEquals(288, bubble.width());
		assertEquals(18 + 400 - 288, bubble.x());
		assertEquals(19 + 2 * TranscriptLayout.LINE_HEIGHT, bubble.height());
	}

	@Test
	void overlongLineCannotWidenTheBubble() {
		assertEquals(288, TranscriptLayout.userBubble(0, 400, 1_000, 1).width());
	}

	@Test
	void gapsSeparateTurnsAndKeepToolAndStatusRunsCompact() {
		assertEquals(0, TranscriptLayout.gapBetween(null, USER));
		assertEquals(8, TranscriptLayout.gapBetween(ASSISTANT, USER));
		assertEquals(8, TranscriptLayout.gapBetween(USER, TOOL));
		assertEquals(8, TranscriptLayout.gapBetween(USER, USER));
		assertEquals(4, TranscriptLayout.gapBetween(ASSISTANT, TOOL));
		assertEquals(4, TranscriptLayout.gapBetween(TOOL, ASSISTANT));
		assertEquals(0, TranscriptLayout.gapBetween(TOOL, TOOL));
		assertEquals(0, TranscriptLayout.gapBetween(SYSTEM, ERROR));
	}
}
