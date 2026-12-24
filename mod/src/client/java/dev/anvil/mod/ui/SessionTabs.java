package dev.anvil.mod.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntFunction;

/**
 * Client-independent state of the open session tabs: their order, titles and which one is active.
 * There is always at least one tab, and tab ids are never reused.
 *
 * <p>Thread-safe: agent threads read the active tab while the client thread changes it.
 *
 * @param <T> per-tab content
 */
public final class SessionTabs<T> {

	public static final int MAX_TITLE_CHARS = 24;

	/** An immutable view of one tab. {@code titled} is true once the title came from a prompt. */
	public record Tab<T>(int id, String title, boolean titled, T content) {}

	private final IntFunction<T> contentFactory;
	private final List<Tab<T>> tabs = new ArrayList<>();
	private int nextId = 1;
	private int activeId;

	public SessionTabs(IntFunction<T> contentFactory) {
		this.contentFactory = Objects.requireNonNull(contentFactory, "contentFactory must not be null");
		create();
	}

	/** Appends a new tab and makes it active. */
	public synchronized Tab<T> create() {
		int id = nextId++;
		Tab<T> tab = new Tab<>(id, defaultTitle(id), false, contentFactory.apply(id));
		tabs.add(tab);
		activeId = id;
		return tab;
	}

	public synchronized List<Tab<T>> list() {
		return List.copyOf(tabs);
	}

	public synchronized Tab<T> active() {
		return tabs.get(indexOf(activeId));
	}

	public synchronized int activeId() {
		return activeId;
	}

	public synchronized int activeIndex() {
		return indexOf(activeId);
	}

	public synchronized boolean activate(int id) {
		if (indexOf(id) < 0) {
			return false;
		}
		activeId = id;
		return true;
	}

	/**
	 * Removes a tab. Closing the active tab activates its right neighbor, or the left one if it was last.
	 * Closing the only tab leaves a fresh one in its place.
	 */
	public synchronized Optional<Tab<T>> close(int id) {
		int index = indexOf(id);
		if (index < 0) {
			return Optional.empty();
		}
		Tab<T> removed = tabs.remove(index);
		if (tabs.isEmpty()) {
			create();
		} else if (activeId == id) {
			activeId = tabs.get(Math.min(index, tabs.size() - 1)).id();
		}
		return Optional.of(removed);
	}

	/** Replaces every tab with one fresh one, for a change of world. Ids keep counting up. */
	public synchronized void reset() {
		tabs.clear();
		create();
	}

	/** Titles a still-untitled tab after the first prompt sent in it. Later prompts leave it alone. */
	public synchronized void titleFromPrompt(int id, String prompt) {
		int index = indexOf(id);
		String title = deriveTitle(prompt);
		if (index < 0 || title.isEmpty() || tabs.get(index).titled()) {
			return;
		}
		tabs.set(index, new Tab<>(id, title, true, tabs.get(index).content()));
	}

	public synchronized void resetTitle(int id) {
		int index = indexOf(id);
		if (index >= 0) {
			tabs.set(index, new Tab<>(id, defaultTitle(id), false, tabs.get(index).content()));
		}
	}

	/** Collapses whitespace and truncates to {@link #MAX_TITLE_CHARS} code points, preferring a word break. */
	public static String deriveTitle(String prompt) {
		if (prompt == null) {
			return "";
		}
		String flat = prompt.replaceAll("\\s+", " ").strip();
		if (flat.codePointCount(0, flat.length()) <= MAX_TITLE_CHARS) {
			return flat;
		}
		String head = flat.substring(0, flat.offsetByCodePoints(0, MAX_TITLE_CHARS - 1));
		int space = head.lastIndexOf(' ');
		if (space >= MAX_TITLE_CHARS / 2) {
			head = head.substring(0, space);
		}
		return head.stripTrailing() + "…";
	}

	private static String defaultTitle(int id) {
		return "Session " + id;
	}

	private int indexOf(int id) {
		for (int i = 0; i < tabs.size(); i++) {
			if (tabs.get(i).id() == id) {
				return i;
			}
		}
		return -1;
	}
}
