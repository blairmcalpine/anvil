package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionTabsTest {

	private final SessionTabs<String> tabs = new SessionTabs<>(id -> "content " + id);

	@Test
	void startsWithOneTabAndCreatesActiveOnes() {
		assertEquals(List.of("Session 1"), titles());

		tabs.create();

		assertEquals(List.of("Session 1", "Session 2"), titles());
		assertEquals(2, tabs.activeId());
		assertEquals("content 2", tabs.active().content());
	}

	@Test
	void switchesOnlyToOpenTabs() {
		tabs.create();

		assertTrue(tabs.activate(1));
		assertEquals(0, tabs.activeIndex());
		assertFalse(tabs.activate(99));
		assertEquals(1, tabs.activeId());
	}

	@Test
	void closingTheActiveTabMovesRightThenLeft() {
		tabs.create();
		tabs.create();
		tabs.activate(2);

		tabs.close(2);
		assertEquals(3, tabs.activeId());

		tabs.close(3);
		assertEquals(1, tabs.activeId());
	}

	@Test
	void closingAnInactiveTabKeepsTheActiveOne() {
		tabs.create();

		tabs.close(1);

		assertEquals(2, tabs.activeId());
		assertEquals(List.of("Session 2"), titles());
	}

	@Test
	void closingTheLastTabOpensAFreshOne() {
		tabs.titleFromPrompt(1, "old work");

		assertEquals("old work", tabs.close(1).orElseThrow().title());

		assertEquals(List.of("Session 2"), titles());
		assertEquals(2, tabs.activeId());
		assertTrue(tabs.close(1).isEmpty());
	}

	@Test
	void firstPromptTitlesTheTabUntilItIsReset() {
		tabs.titleFromPrompt(1, "  build a\n\thut ");
		tabs.titleFromPrompt(1, "now add a door");
		assertEquals(List.of("build a hut"), titles());

		tabs.resetTitle(1);
		assertEquals(List.of("Session 1"), titles());
		tabs.titleFromPrompt(1, "now add a door");
		assertEquals(List.of("now add a door"), titles());
	}

	@Test
	void longTitlesTruncateAtAWordBreakWithoutSplittingCodePoints() {
		assertEquals("Build a large stone…", SessionTabs.deriveTitle("Build a large stone castle with towers"));
		assertEquals("a".repeat(23) + "…", SessionTabs.deriveTitle("a".repeat(40)));
		assertEquals("🏰".repeat(23) + "…", SessionTabs.deriveTitle("🏰".repeat(40)));
		assertEquals("", SessionTabs.deriveTitle("   "));
	}

	private List<String> titles() {
		return tabs.list().stream().map(SessionTabs.Tab::title).toList();
	}
}
