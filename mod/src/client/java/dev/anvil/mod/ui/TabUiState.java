package dev.anvil.mod.ui;

/**
 * What the player left in a tab's prompt box and view. It lives with the tab, not the screen, because
 * the screen is recreated every time it opens. Client thread only, except for the {@link #queue()}.
 */
public final class TabUiState {

	private final InputHistory history = new InputHistory();
	private final ScrollPosition scroll = new ScrollPosition();
	private final MessageQueue queue = new MessageQueue();
	private String draft = "";

	public InputHistory history() {
		return history;
	}

	public ScrollPosition scroll() {
		return scroll;
	}

	public MessageQueue queue() {
		return queue;
	}

	public String draft() {
		return draft;
	}

	public void setDraft(String draft) {
		this.draft = draft;
	}
}
