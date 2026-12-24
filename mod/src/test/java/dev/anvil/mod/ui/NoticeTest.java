package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NoticeTest {

	private final Notice notice = new Notice(2, "hut", Notice.Kind.FINISHED, "");

	@Test
	void silentOnlyForTheTabThePlayerIsLookingAt() {
		assertFalse(notice.isNews(true, 2));
		assertTrue(notice.isNews(true, 1));
		assertTrue(notice.isNews(false, 2));
	}
}
