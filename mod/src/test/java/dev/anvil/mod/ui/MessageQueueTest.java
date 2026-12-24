package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MessageQueueTest {

	private final MessageQueue queue = new MessageQueue();
	/** Stands in for the run's own queue. */
	private final List<String> run = new ArrayList<>();

	@Test
	void deliveryAndWithdrawalBothRemoveAPendingMessage() {
		send("first");
		send("second");
		long secondId = queue.pending().get(1).id();

		run.remove("first");
		queue.delivered("first");

		assertEquals(Optional.of("second"), queue.withdraw(secondId, run::remove));
		assertTrue(queue.pending().isEmpty());
		assertTrue(run.isEmpty());
	}

	@Test
	void aMessageTheRunAlreadyTookCannotBeWithdrawn() {
		send("first");
		long id = queue.pending().getFirst().id();
		run.clear();

		assertEquals(Optional.empty(), queue.withdraw(id, run::remove));
		assertEquals(1, queue.pending().size());
	}

	@Test
	void stopReturnsUndeliveredMessagesInFrontOfTheDraft() {
		send("first");
		send("second");

		queue.reclaim(run::remove);

		assertEquals(Optional.of("first\n\nsecond\n\nhalf typed"), queue.mergeReturned("half typed"));
		assertEquals(Optional.empty(), queue.mergeReturned("half typed"));
	}

	@Test
	void stopLeavesAMessageThatIsAboutToBeDelivered() {
		send("first");
		run.clear();

		queue.reclaim(run::remove);

		assertEquals(1, queue.pending().size());
		queue.reclaimAll(run::remove);
		assertEquals(Optional.of("first"), queue.mergeReturned(""));
	}

	private void send(String text) {
		queue.add(text);
		run.add(text);
	}
}
