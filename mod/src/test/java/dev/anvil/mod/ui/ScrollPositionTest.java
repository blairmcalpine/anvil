package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScrollPositionTest {

	private final ScrollPosition scroll = new ScrollPosition();

	@Test
	void followsNewRowsUntilThePlayerScrollsUp() {
		assertEquals(100, scroll.resolve(100));
		assertEquals(150, scroll.resolve(150));

		scroll.scrollBy(-40);

		assertFalse(scroll.isFollowing());
		assertEquals(110, scroll.resolve(400));
	}

	@Test
	void scrollingBackToTheBottomFollowsAgain() {
		scroll.resolve(100);
		scroll.scrollBy(-40);
		scroll.scrollBy(500);

		assertTrue(scroll.isFollowing());
		assertEquals(300, scroll.resolve(300));
	}

	@Test
	void lastFramesPositionIsReadableBeforeAFollowingViewMoves() {
		scroll.resolve(100);

		assertEquals(100, scroll.top());
		scroll.resolve(160);
		scroll.setOffsetFromBottom(60);

		assertEquals(100, scroll.top());
		assertFalse(scroll.isFollowing());
	}

	@Test
	void contentThatStopsOverflowingResetsToTheTail() {
		scroll.resolve(100);
		scroll.scrollBy(-40);

		assertEquals(0, scroll.resolve(0));
		assertEquals(80, scroll.resolve(80));
	}
}
