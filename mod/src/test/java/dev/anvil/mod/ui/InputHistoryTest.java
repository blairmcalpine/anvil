package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class InputHistoryTest {

	private final InputHistory history = new InputHistory();

	@Test
	void upWalksBackAndDownReturnsToTheUnsentDraft() {
		history.add("build a hut");
		history.add("add a door");

		assertEquals(Optional.of("add a door"), history.older("half typed"));
		assertEquals(Optional.of("build a hut"), history.older("add a door"));
		assertEquals(Optional.empty(), history.older("build a hut"));
		assertEquals(Optional.of("add a door"), history.newer());
		assertEquals(Optional.of("half typed"), history.newer());
		assertEquals(Optional.empty(), history.newer());
	}

	@Test
	void editingARecalledMessageMakesItTheDraft() {
		history.add("build a hut");
		history.older("");

		history.edited("build a hut");
		assertEquals(InputHistory.Arrow.NEWER, history.arrow(false, true, false, false));

		history.edited("build a big hut");

		assertEquals(Optional.empty(), history.newer());
		assertEquals(Optional.of("build a hut"), history.older("build a big hut"));
		assertEquals(Optional.of("build a big hut"), history.newer());
	}

	@Test
	void repeatsMoveToTheFrontInsteadOfPilingUp() {
		history.add("undo that");
		history.add("build a hut");
		history.add("undo that");

		assertEquals(Optional.of("undo that"), history.older(""));
		assertEquals(Optional.of("build a hut"), history.older(""));
		assertEquals(Optional.empty(), history.older(""));
	}

	@Test
	void arrowsLeaveTheTextOnlyFromItsEdgeLines() {
		history.add("earlier");

		assertEquals(InputHistory.Arrow.MOVE, history.arrow(true, false, false, false));
		assertEquals(InputHistory.Arrow.JUMP_TO_START, history.arrow(true, true, false, false));
		assertEquals(InputHistory.Arrow.OLDER, history.arrow(true, true, false, true));
		assertEquals(InputHistory.Arrow.OLDER, history.arrow(true, true, true, true));
		assertEquals(InputHistory.Arrow.JUMP_TO_END, history.arrow(false, true, false, false));
	}
}
