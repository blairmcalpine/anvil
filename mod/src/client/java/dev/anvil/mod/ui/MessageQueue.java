package dev.anvil.mod.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Follow-ups typed during a run that the model has not been given yet, plus the ones on their way back to
 * the prompt box. The client thread adds and withdraws them; the agent thread reports delivery.
 */
public final class MessageQueue {

	public record Queued(long id, String text) {}

	private final List<Queued> pending = new ArrayList<>();
	private final List<String> returned = new ArrayList<>();
	private long nextId = 1;

	public synchronized void add(String text) {
		pending.add(new Queued(nextId++, text));
	}

	public synchronized List<Queued> pending() {
		return List.copyOf(pending);
	}

	public synchronized void delivered(String text) {
		for (int i = 0; i < pending.size(); i++) {
			if (pending.get(i).text().equals(text)) {
				pending.remove(i);
				return;
			}
		}
	}

	/**
	 * Takes one message back out of the queue.
	 *
	 * @param unqueue removes the text from the run's queue, returning false if the run already took it
	 */
	public synchronized Optional<String> withdraw(long id, Predicate<String> unqueue) {
		for (int i = 0; i < pending.size(); i++) {
			Queued queued = pending.get(i);
			if (queued.id() == id && unqueue.test(queued.text())) {
				pending.remove(i);
				return Optional.of(queued.text());
			}
		}
		return Optional.empty();
	}

	/** On Stop: hands back every message the run has not taken. The rest are about to be delivered. */
	public synchronized void reclaim(Predicate<String> unqueue) {
		pending.removeIf(queued -> {
			boolean taken = unqueue.test(queued.text());
			if (taken) {
				returned.add(queued.text());
			}
			return taken;
		});
	}

	/** After a run has ended, when anything still pending can no longer be delivered. */
	public synchronized void reclaimAll(Predicate<String> unqueue) {
		for (Queued queued : pending) {
			unqueue.test(queued.text());
			returned.add(queued.text());
		}
		pending.clear();
	}

	/** The prompt box text with any returned messages in front of it, or empty if none came back. */
	public synchronized Optional<String> mergeReturned(String draft) {
		if (returned.isEmpty()) {
			return Optional.empty();
		}
		List<String> parts = new ArrayList<>(returned);
		returned.clear();
		if (!draft.isBlank()) {
			parts.add(draft);
		}
		return Optional.of(String.join("\n\n", parts));
	}
}
