package dev.anvil.mod.ui;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Keeps wrapped rows between frames, so only what changed is wrapped again. A block is rebuilt when its
 * state (content, width, what is expanded) differs, and forgotten once a frame goes by without it.
 *
 * @param <V> the rows of one block
 */
public final class RowCache<V> {

	private record Slot<V>(Object state, V rows) {}

	private Map<Long, Slot<V>> previous = new HashMap<>();
	private Map<Long, Slot<V>> current = new HashMap<>();

	public V get(long id, Object state, Supplier<V> wrap) {
		Slot<V> slot = previous.get(id);
		if (slot == null || !slot.state().equals(state)) {
			slot = new Slot<>(state, wrap.get());
		}
		current.put(id, slot);
		return slot.rows();
	}

	public void endFrame() {
		previous = current;
		current = new HashMap<>();
	}
}
