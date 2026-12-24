package dev.anvil.mod.ui;

/**
 * Something a run did that a player who is not looking at its tab should hear about. Runs the player
 * stopped raise none.
 *
 * @param subject the tool waiting for approval, otherwise empty
 */
public record Notice(int tabId, String tabTitle, Kind kind, String subject) {

	public enum Kind {
		FINISHED,
		/** Reached the step limit. */
		PAUSED,
		FAILED,
		NEEDS_APPROVAL
	}

	public String message() {
		return switch (kind) {
			case FINISHED -> "Finished";
			case PAUSED -> "Paused at the step limit";
			case FAILED -> "Failed";
			case NEEDS_APPROVAL -> "Needs approval: " + subject;
		};
	}

	/** The open screen already shows everything about its active tab. */
	public boolean isNews(boolean screenOpen, int activeTabId) {
		return !screenOpen || activeTabId != tabId;
	}
}
