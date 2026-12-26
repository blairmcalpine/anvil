package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToggleKeyTest {

	@Test
	void aBareLetterWhileTypingIsText() {
		assertFalse(ToggleKey.closes(true, false, true, false));
	}

	@Test
	void theKeyClosesWithAModifierOutsideATextBoxOrAsAnFKey() {
		assertTrue(ToggleKey.closes(true, true, true, false));
		assertTrue(ToggleKey.closes(true, false, false, false));
		assertTrue(ToggleKey.closes(true, false, true, true));
	}

	@Test
	void anotherKeyNeverCloses() {
		assertFalse(ToggleKey.closes(false, true, false, true));
	}
}
