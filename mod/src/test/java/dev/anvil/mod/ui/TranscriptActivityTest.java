package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranscriptActivityTest {

	private static final long NOW = 1_000_320;

	@Test
	void idleShowsNothing() {
		assertEquals("", TranscriptLayout.activityLine(TranscriptStore.Activity.IDLE, NOW));
	}

	@Test
	void elapsedTimeAppearsOnlyOnceItIsWorthCounting() {
		assertEquals("Thinking", withoutSpinner(activity(TranscriptStore.ActivityKind.THINKING, "", NOW - 1_500)));
		assertEquals("Thinking · 4s", withoutSpinner(activity(TranscriptStore.ActivityKind.THINKING, "", NOW - 4_200)));
		assertEquals("Running render_region · 3s",
				withoutSpinner(activity(TranscriptStore.ActivityKind.RUNNING_TOOL, "render_region", NOW - 3_000)));
		assertEquals("Waiting for your approval",
				withoutSpinner(activity(TranscriptStore.ActivityKind.WAITING_APPROVAL, "fill_box", NOW - 9_000)));
	}

	@Test
	void retryCountsDownToTheNextAttempt() {
		TranscriptStore.Activity retry = new TranscriptStore.Activity(
				TranscriptStore.ActivityKind.RETRYING, "Rate limited by Anthropic.", NOW, NOW + 11_200, 2, 8);

		assertEquals("↻ Rate limited by Anthropic. Retrying in 12s (2/8)", TranscriptLayout.activityLine(retry, NOW));
		assertEquals("↻ Rate limited by Anthropic. Retrying… (2/8)",
				TranscriptLayout.activityLine(retry, NOW + 11_500));
	}

	@Test
	void sentRetryAndToolCallSayWhatIsBeingWaitedFor() {
		TranscriptStore store = new TranscriptStore();
		store.setAwaitingRetry(2, 8);
		TranscriptStore.Activity awaiting = store.activity();
		assertEquals("↻ Retry 2/8 sent. Waiting for the model · 4s",
				TranscriptLayout.activityLine(awaiting, awaiting.sinceMs() + 4_200));

		assertEquals("Preparing a tool call · 3s",
				withoutSpinner(activity(TranscriptStore.ActivityKind.PREPARING_TOOL, "", NOW - 3_000)));
	}

	@Test
	void liveThoughtHeaderCountsOnlyWhileThinking() {
		TranscriptStore store = new TranscriptStore();
		store.appendReasoningDelta("Use spruce.");
		TranscriptStore.Entry entry = store.snapshotEntries().getFirst();

		assertEquals("▸ ⣾ Thinking", TranscriptLayout.liveThoughtHeader(
				entry, false, activity(TranscriptStore.ActivityKind.THINKING, "", NOW - 1_500), NOW));
		assertEquals("▾ ⣾ Thinking for 4s", TranscriptLayout.liveThoughtHeader(
				entry, true, activity(TranscriptStore.ActivityKind.THINKING, "", NOW - 4_200), NOW));
		assertEquals("▸ Thinking", TranscriptLayout.liveThoughtHeader(
				entry, false, activity(TranscriptStore.ActivityKind.STOPPING, "", NOW - 4_200), NOW));
	}

	@Test
	void activityRowGivesWayToTheLiveThoughtRow() {
		TranscriptStore store = new TranscriptStore();
		TranscriptStore.Activity thinking = activity(TranscriptStore.ActivityKind.THINKING, "", NOW);
		assertTrue(TranscriptLayout.showsActivityRow(thinking, store.snapshotEntries()));

		store.appendReasoningDelta("Use spruce.");
		assertFalse(TranscriptLayout.showsActivityRow(thinking, store.snapshotEntries()));
		assertTrue(TranscriptLayout.showsActivityRow(
				activity(TranscriptStore.ActivityKind.STOPPING, "", NOW), store.snapshotEntries()));

		store.finishReasoning(1_000);
		assertTrue(TranscriptLayout.showsActivityRow(thinking, store.snapshotEntries()));
	}

	@Test
	void repeatingAnActivityKeepsItsTimer() {
		TranscriptStore store = new TranscriptStore();
		store.setActivity(TranscriptStore.ActivityKind.THINKING);
		long since = store.activity().sinceMs();

		store.setActivity(TranscriptStore.ActivityKind.THINKING);
		assertEquals(since, store.activity().sinceMs());

		store.setActivity(TranscriptStore.ActivityKind.IDLE);
		assertTrue(store.activity().isIdle());
	}

	@Test
	void retryDropsTheHalfStreamedReplySoItIsNotShownTwice() {
		TranscriptStore store = new TranscriptStore();
		store.add(TranscriptStore.EntryKind.USER, "build a house");
		store.appendAssistantDelta("Sure, I'll st");

		store.discardAssistantStream();
		store.appendAssistantDelta("Sure, I'll start.");

		List<TranscriptStore.Entry> entries = store.snapshotEntries();
		assertEquals(2, entries.size());
		assertEquals("Sure, I'll start.", entries.get(1).text());
	}

	@Test
	void reasoningCollapsesToHowLongItTook() {
		TranscriptStore store = new TranscriptStore();
		store.appendReasoningDelta("**Plan**\n");
		store.appendReasoningDelta("Use spruce.");
		assertTrue(store.snapshotEntries().getFirst().isStillThinking());

		store.finishReasoning(4_300);
		store.appendAssistantDelta("Building.");

		List<TranscriptStore.Entry> entries = store.snapshotEntries();
		assertEquals(2, entries.size());
		assertEquals("▸ Thought for 4s", TranscriptLayout.thoughtHeader(entries.get(0), false));
		assertEquals("▾ Thought for 4s", TranscriptLayout.thoughtHeader(entries.get(0), true));
		assertEquals("Plan\nUse spruce.", TranscriptLayout.reasoningText(entries.get(0).detail()));
	}

	@Test
	void hiddenReasoningStillShowsItsDuration() {
		TranscriptStore store = new TranscriptStore();
		store.finishReasoning(65_000);
		store.finishReasoning(400);

		List<TranscriptStore.Entry> entries = store.snapshotEntries();
		assertEquals("Thought for 1m 5s", TranscriptLayout.thoughtHeader(entries.get(0), false));
		assertEquals("Thought briefly", TranscriptLayout.thoughtHeader(entries.get(1), false));
	}

	@Test
	void retryDropsReasoningFromTheFailedAttemptOnly() {
		TranscriptStore store = new TranscriptStore();
		store.appendReasoningDelta("first step");
		store.finishReasoning(1_000);
		store.appendAssistantDelta("Step one.");
		store.endAssistantStream();
		store.appendReasoningDelta("second step");
		store.finishReasoning(1_000);
		store.appendAssistantDelta("Step tw");

		store.discardAssistantStream();

		assertEquals(List.of("first step", ""), store.snapshotEntries().stream().map(TranscriptStore.Entry::detail).toList());
	}

	@Test
	void discardLeavesFinishedRepliesAlone() {
		TranscriptStore store = new TranscriptStore();
		store.appendAssistantDelta("Done.");
		store.endAssistantStream();

		store.discardAssistantStream();

		assertEquals(1, store.snapshotEntries().size());
	}

	@Test
	void errorsKeepTechnicalDetailSeparate() {
		TranscriptStore store = new TranscriptStore();
		store.addError("Rate limited by Gemini. Gave up after 8 retries.", "Gemini API error 429: {\"error\":{}}");
		store.addError("Same text", "Same text");

		List<TranscriptStore.Entry> entries = store.snapshotEntries();
		assertEquals(TranscriptStore.EntryKind.ERROR, entries.get(0).kind());
		assertEquals("Rate limited by Gemini. Gave up after 8 retries.", entries.get(0).text());
		assertEquals("Gemini API error 429: {\"error\":{}}", entries.get(0).detail());
		assertEquals("", entries.get(1).detail());
	}

	private static TranscriptStore.Activity activity(TranscriptStore.ActivityKind kind, String label, long since) {
		return new TranscriptStore.Activity(kind, label, since, 0, 0, 0);
	}

	/** Drops the animated spinner glyph and its space. */
	private static String withoutSpinner(TranscriptStore.Activity activity) {
		return TranscriptLayout.activityLine(activity, NOW).substring(2);
	}
}
