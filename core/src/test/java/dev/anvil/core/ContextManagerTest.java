package dev.anvil.core;

import dev.anvil.core.agent.ContextManager;
import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;
import dev.anvil.core.tool.ToolResult;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContextManagerTest {

	@Test
	void truncatesOversizedToolOutput() {
		ToolResult big = ToolResult.ok("x".repeat(500));
		ToolResult bounded = big.truncateTo(100);

		assertTrue(bounded.truncated());
		assertTrue(bounded.text().contains("omitted 400 characters"));
	}

	@Test
	void doesNotTruncateWithinLimitAndRejectsNegativeLimit() {
		ToolResult small = ToolResult.ok("hello");
		ToolResult bounded = small.truncateTo(5);

		assertFalse(bounded.truncated());
		assertEquals("hello", bounded.text());
		assertThrows(IllegalArgumentException.class, () -> small.truncateTo(-1));
	}

	@Test
	void compactsOlderMessagesWhenOverBudget() {
		List<Message> history = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			history.add(Message.user("Turn " + i + " " + "a".repeat(200)));
		}

		ContextManager.CompactionResult result = ContextManager.compactIfNeeded(history, 150, 170);
		assertTrue(result.compacted());
		assertEquals(5, result.messages().size()); // first request + summary + 3 recent
		assertEquals(history.getFirst(), result.messages().get(0));
		assertTrue(result.messages().get(1).plainText().contains("Compacted earlier conversation summary"));
	}

	@Test
	void doesNotOrphanToolResultWhenSplitting() {
		List<Message> history = List.of(
				Message.user("First turn " + "a".repeat(400)),
				Message.assistant(List.of(new ContentBlock.ToolCall("c1", "scan", null))),
				Message.toolResult("c1", "scan", "stone " + "b".repeat(400), false),
				Message.assistantText("Done scanning.")
		);

		// Room for the reply and the result would naively split right before the TOOL message.
		ContextManager.CompactionResult result = ContextManager.compactIfNeeded(history, 50, 120);
		assertTrue(result.compacted());
		// After the first request and the summary, the next message must NOT be an orphaned TOOL result.
		assertNotEquals(Role.TOOL, result.messages().get(2).role());
		assertEquals(Role.ASSISTANT, result.messages().get(2).role());
	}

	@Test
	void skipsCompactionWhenUnderBudgetOrTooFewMessages() {
		List<Message> history = List.of(Message.user("short"), Message.assistantText("reply"));
		ContextManager.CompactionResult result = ContextManager.compactIfNeeded(history, 10_000, 1);

		assertFalse(result.compacted());
		assertEquals(2, result.messages().size());
	}
}
