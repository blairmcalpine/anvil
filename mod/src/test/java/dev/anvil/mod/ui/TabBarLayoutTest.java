package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TabBarLayoutTest {

	@Test
	void fewTabsSitSideBySideAtFullWidthWithoutArrows() {
		TabBarLayout layout = TabBarLayout.of(10, 400, 2, 0, 0);

		assertNull(layout.previous());
		assertNull(layout.next());
		assertEquals(new TabBarLayout.Box(10, 120), layout.tabs().get(0).bounds());
		assertEquals(new TabBarLayout.Box(132, 120), layout.tabs().get(1).bounds());
		assertEquals(new TabBarLayout.Box(254, 14), layout.add());
	}

	@Test
	void tabsShrinkBeforeOverflowing() {
		TabBarLayout layout = TabBarLayout.of(0, 300, 4, 0, 0);

		assertNull(layout.previous());
		assertEquals(4, layout.tabs().size());
		assertEquals(69, layout.tabs().get(0).bounds().width());
		assertTrue(layout.add().right() <= 300);
	}

	@Test
	void overflowShowsAWindowThatFollowsTheActiveTab() {
		TabBarLayout atStart = TabBarLayout.of(0, 200, 10, 0, 0);
		assertNotNull(atStart.previous());
		assertEquals(List.of(0, 1), indexes(atStart));

		TabBarLayout movedRight = TabBarLayout.of(0, 200, 10, 5, atStart.firstVisible());
		assertEquals(List.of(4, 5), indexes(movedRight));

		// Selecting the other visible tab does not shift the window.
		assertEquals(List.of(4, 5), indexes(TabBarLayout.of(0, 200, 10, 4, movedRight.firstVisible())));
		assertEquals(List.of(8, 9), indexes(TabBarLayout.of(0, 200, 10, 9, 0)));
		// Closing tabs cannot leave the window past the end.
		assertEquals(List.of(2, 3, 4), indexes(TabBarLayout.of(0, 220, 5, 4, 8)));
	}

	@Test
	void nothingExtendsPastTheBar() {
		for (int width = 60; width <= 500; width++) {
			for (int count = 1; count <= 30; count++) {
				TabBarLayout layout = TabBarLayout.of(7, width, count, count - 1, 0);
				assertTrue(layout.add().right() <= 7 + width, width + "px, " + count + " tabs");
				for (TabBarLayout.Slot slot : layout.tabs()) {
					assertTrue(slot.bounds().x() >= 7 && slot.bounds().right() <= layout.add().x());
				}
				assertTrue(indexes(layout).contains(count - 1));
			}
		}
	}

	@Test
	void hitsDistinguishSelectCloseAndButtons() {
		TabBarLayout layout = TabBarLayout.of(0, 200, 10, 0, 0);
		TabBarLayout.Slot second = layout.tabs().get(1);

		assertEquals(new TabBarLayout.Hit(TabBarLayout.Target.SELECT, 1), layout.hit(second.bounds().x()));
		assertEquals(new TabBarLayout.Hit(TabBarLayout.Target.CLOSE, 1), layout.hit(second.close().x()));
		assertEquals(TabBarLayout.Target.PREVIOUS, layout.hit(layout.previous().x()).target());
		assertEquals(TabBarLayout.Target.NEXT, layout.hit(layout.next().x()).target());
		assertEquals(TabBarLayout.Target.ADD, layout.hit(layout.add().x()).target());
		assertEquals(TabBarLayout.Target.NONE, layout.hit(layout.add().right() + 1).target());
	}

	private static List<Integer> indexes(TabBarLayout layout) {
		return layout.tabs().stream().map(TabBarLayout.Slot::index).toList();
	}
}
