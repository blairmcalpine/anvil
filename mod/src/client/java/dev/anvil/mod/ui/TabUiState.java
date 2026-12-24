package dev.anvil.mod.ui;

/**
 * What the player left in a tab's prompt box and view. It lives with the tab, not the screen, because
 * the screen is recreated every time it opens. Client thread only.
 */
public final class TabUiState {

	private final InputHistory history = new InputHistory();

	public InputHistory history() {
		return history;
	}
}
