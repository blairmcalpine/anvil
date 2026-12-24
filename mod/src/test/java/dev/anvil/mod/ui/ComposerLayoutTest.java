package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
	void buttonsShrinkOnlyWhenTheyDoNotFit() {
		assertArrayEquals(new int[]{50, 60}, ComposerLayout.fitWidths(200, 4, 50, 60));

		int[] shrunk = ComposerLayout.fitWidths(288, 4, 54, 48, 60, 48, 48, 58);
		int total = 0;
		for (int width : shrunk) {
			total += width;
		}
		assertTrue(total + 5 * 4 <= 288);
		assertTrue(shrunk[2] >= 48, "Resume must stay readable");
	}
}
