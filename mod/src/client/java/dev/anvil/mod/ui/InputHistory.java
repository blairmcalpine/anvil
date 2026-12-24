package dev.anvil.mod.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Messages sent from one tab, recalled with Up and Down the way pi's editor does it. */
public final class InputHistory {

	/** What an arrow key should do in the prompt box. */
	public enum Arrow {
		/** Move the cursor as usual. */
		MOVE,
		OLDER,
		NEWER,
		JUMP_TO_START,
		JUMP_TO_END
	}

	private static final int MAX_ENTRIES = 100;
	private static final int NOT_BROWSING = -1;

	/** Newest first. */
	private final List<String> entries = new ArrayList<>();
	private int index = NOT_BROWSING;
	/** What was being typed before the first Up. */
	private String draft = "";

	public void add(String message) {
		stopBrowsing();
		if (message == null || message.isBlank()) {
			return;
		}
		entries.remove(message);
		entries.addFirst(message);
		if (entries.size() > MAX_ENTRIES) {
			entries.removeLast();
		}
	}

	/**
	 * Arrows only leave the text from its first or last line. Up in the middle of an unsent draft first
	 * goes to the start of the line, so a stray press does not swap the draft out.
	 */
	public Arrow arrow(boolean up, boolean onEdgeLine, boolean empty, boolean atStart) {
		if (!onEdgeLine) {
			return Arrow.MOVE;
		}
		if (up) {
			return empty || atStart || index != NOT_BROWSING ? Arrow.OLDER : Arrow.JUMP_TO_START;
		}
		return index != NOT_BROWSING ? Arrow.NEWER : Arrow.JUMP_TO_END;
	}

	/** The message before the one shown, or empty at the oldest. {@code current} is saved on the way in. */
	public Optional<String> older(String current) {
		if (index + 1 >= entries.size()) {
			return Optional.empty();
		}
		if (index == NOT_BROWSING) {
			draft = current;
		}
		return Optional.of(entries.get(++index));
	}

	/** The message after the one shown, ending with the saved draft. */
	public Optional<String> newer() {
		if (index == NOT_BROWSING) {
			return Optional.empty();
		}
		return Optional.of(--index == NOT_BROWSING ? draft : entries.get(index));
	}

	/** Editing a recalled message makes it the new draft. */
	public void edited(String text) {
		if (index != NOT_BROWSING && !entries.get(index).equals(text)) {
			stopBrowsing();
		}
	}

	public void stopBrowsing() {
		index = NOT_BROWSING;
		draft = "";
	}
}
