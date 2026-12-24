package dev.anvil.mod.ui;

import java.util.List;

/** What an untouched tab shows: example builds, or how to finish setting up. */
public final class Welcome {

	public static final List<String> EXAMPLES = List.of(
			"Build a small oak cabin where I'm looking",
			"Build a stone watchtower next to me",
			"Make a garden with a path and a fountain here");

	private Welcome() {}

	/**
	 * Notices such as "Settings saved" do not count as a conversation. A restored session can be resumed
	 * before its messages are on screen, so that counts as one.
	 */
	public static boolean isShown(List<TranscriptStore.Entry> entries, boolean running, boolean canResume) {
		return !running && !canResume && entries.stream().allMatch(entry ->
				entry.kind() == TranscriptStore.EntryKind.SYSTEM || entry.kind() == TranscriptStore.EntryKind.ERROR);
	}
}
