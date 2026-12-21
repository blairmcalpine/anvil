package dev.anvil.mod.bridge;

import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.network.chat.Component;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * Thread-safe ring buffer of recent chat and game/command feedback messages.
 * Gives the agent the Minecraft equivalent of reading stdout/stderr after running a command.
 */
public final class ChatHistory {

	private static final int MAX_ENTRIES = 200;
	private static final Deque<Entry> ENTRIES = new ArrayDeque<>(MAX_ENTRIES);

	private ChatHistory() {}

	public static void register() {
		ClientReceiveMessageEvents.CHAT.register((message, signedMessage, sender, params, receptionTimestamp) ->
				record("chat", message));
		ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
			if (!overlay) {
				record("game", message);
			}
		});
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> clear());
	}

	public static void clear() {
		synchronized (ENTRIES) {
			ENTRIES.clear();
		}
	}

	public static void record(String source, Component message) {
		if (message == null) {
			return;
		}
		String text = message.getString();
		if (text == null || text.isBlank()) {
			return;
		}
		// Skip Anvil's own UI status lines so command feedback isn't drowned out.
		if (text.startsWith("[Anvil]")) {
			return;
		}
		synchronized (ENTRIES) {
			if (ENTRIES.size() >= MAX_ENTRIES) {
				ENTRIES.removeFirst();
			}
			ENTRIES.addLast(new Entry(Instant.now(), source, text));
		}
	}

	public static List<Entry> recent(int limit, String filter) {
		int clamped = Math.max(1, Math.min(MAX_ENTRIES, limit));
		String needle = filter == null ? "" : filter.trim().toLowerCase(Locale.ROOT);
		List<Entry> snapshot;
		synchronized (ENTRIES) {
			snapshot = new ArrayList<>(ENTRIES);
		}
		List<Entry> result = new ArrayList<>();
		for (int i = snapshot.size() - 1; i >= 0 && result.size() < clamped; i--) {
			Entry entry = snapshot.get(i);
			if (needle.isEmpty() || entry.text().toLowerCase(Locale.ROOT).contains(needle)) {
				result.add(entry);
			}
		}
		java.util.Collections.reverse(result);
		return result;
	}

	public record Entry(Instant timestamp, String source, String text) {}
}
