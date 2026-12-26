package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComposerLayoutTest {

	private static final int TOP = 54;
	/** The smallest window Minecraft keeps when the GUI scale is large. */
	private static final int SMALL = 240;
	private static final int TALL = 540;

	@Test
	void oneLineDraftKeepsTheUsualFooter() {
		ComposerLayout.Plan plan = ComposerLayout.plan(TALL, TOP, 1, -1, 0);

		assertEquals(TALL - 34, plan.buttonsY());
		assertEquals(18, plan.inputHeight());
		assertEquals(TALL - 58, plan.inputY());
		assertEquals(TALL - 64, plan.transcriptBottom());
	}

	@Test
	void boxGrowsUpwardWithTheDraftUpToSixLines() {
		ComposerLayout.Plan three = ComposerLayout.plan(TALL, TOP, 3, -1, 0);
		ComposerLayout.Plan many = ComposerLayout.plan(TALL, TOP, 40, -1, 0);

		assertEquals(3 * 9 + 8, three.inputHeight());
		assertEquals(6 * 9 + 8, many.inputHeight());
		assertEquals(many.buttonsY() - 6, many.inputY() + many.inputHeight());
		assertEquals(many.inputY() - 6, many.transcriptBottom());
	}

	@Test
	void smallWindowsKeepSomeTranscriptAboveALongPromptAndDraft() {
		ComposerLayout.Plan plan = ComposerLayout.plan(SMALL, TOP, 40, 30, 0);

		assertTrue(plan.approvalLines() >= 1);
		assertTrue(plan.transcriptBottom() - TOP >= 40, "transcript " + (plan.transcriptBottom() - TOP));
		assertTrue(plan.bannerTop() + ComposerLayout.BANNER_HEIGHT <= plan.inputY());
		assertTrue(plan.approvalTop() < plan.bannerTop());
	}

	@Test
	void approvalDetailIsNeverHiddenCompletely() {
		ComposerLayout.Plan plan = ComposerLayout.plan(150, TOP, 6, 4, 0);

		assertEquals(1, plan.approvalLines());
		assertEquals(18, plan.inputHeight());
	}

	@Test
	void queuedMessagesSitBetweenTheTranscriptAndTheBox() {
		ComposerLayout.Plan plan = ComposerLayout.plan(TALL, TOP, 1, -1, 2);
		ComposerLayout.Plan many = ComposerLayout.plan(TALL, TOP, 1, -1, 9);

		assertEquals(2, plan.queueRows());
		assertEquals(plan.inputY() - 2 * 11 - 3, plan.queueTop());
		assertEquals(plan.queueTop() - 6, plan.transcriptBottom());
		assertEquals(4, many.queueRows());
	}

	@Test
	void aQueuedMessageStaysVisibleWhenSpaceRunsOut() {
		ComposerLayout.Plan plan = ComposerLayout.plan(150, TOP, 6, 4, 3);

		assertEquals(1, plan.queueRows());
	}

	@Test
	void theArrowSendsQueuesStopsOrWaits() {
		assertEquals(ComposerLayout.SendAction.SEND, ComposerLayout.sendAction(false, false, false));
		assertEquals(ComposerLayout.SendAction.DISABLED, ComposerLayout.sendAction(false, true, false));
		assertEquals(ComposerLayout.SendAction.QUEUE, ComposerLayout.sendAction(true, false, false));
		assertEquals(ComposerLayout.SendAction.STOP, ComposerLayout.sendAction(true, true, false));
		for (boolean running : new boolean[]{false, true}) {
			for (boolean blank : new boolean[]{false, true}) {
				assertEquals(ComposerLayout.SendAction.DISABLED, ComposerLayout.sendAction(running, blank, true));
			}
		}
	}

	@Test
	void theArrowStaysSquareAtTheRightEdge() {
		ComposerLayout.Toolbar toolbar = ComposerLayout.toolbar(10, 400, 80);

		assertEquals(10, toolbar.pickerX());
		assertEquals(90, toolbar.pickerWidth());
		assertEquals(18, toolbar.arrowSize());
		assertEquals(410, toolbar.arrowX() + toolbar.arrowSize());
	}

	@Test
	void aLongPickerLabelNeverOverlapsTheArrow() {
		for (int width = 18; width <= 200; width++) {
			ComposerLayout.Toolbar toolbar = ComposerLayout.toolbar(10, width, 500);

			assertTrue(toolbar.pickerWidth() >= 0, "width " + width);
			assertTrue(toolbar.pickerX() + toolbar.pickerWidth() <= toolbar.arrowX(), "width " + width);
			assertEquals(10 + width, toolbar.arrowX() + toolbar.arrowSize(), "width " + width);
		}
	}
}
