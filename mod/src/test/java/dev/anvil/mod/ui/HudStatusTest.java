package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HudStatusTest {

	/** A multiple of a full spinner cycle (8 * 80ms), so the first frame is showing. */
	private static final long NOW = 1_000_320;

	@Test
	void allIdleShowsNothing() {
		assertTrue(HudStatus.select(List.of(), 1, NOW, "G").isEmpty());
		assertTrue(HudStatus.select(
				List.of(idle(1, "Session 1"), idle(2, "Session 2")), 1, NOW, "G").isEmpty());
	}

	@Test
	void everyActivityKindFormats() {
		Map<TranscriptStore.ActivityKind, String> expected = Map.ofEntries(
				Map.entry(TranscriptStore.ActivityKind.IDLE, ""),
				Map.entry(TranscriptStore.ActivityKind.THINKING, "⣾ Thinking · 4s"),
				Map.entry(TranscriptStore.ActivityKind.GENERATING, "⣾ Writing"),
				Map.entry(TranscriptStore.ActivityKind.RUNNING_TOOL, "⣾ Running place_blocks · 4s"),
				Map.entry(TranscriptStore.ActivityKind.WAITING_APPROVAL, "! Approve place_blocks · press G"),
				Map.entry(TranscriptStore.ActivityKind.RETRYING, "↻ Retrying in 12s (2/8)"),
				Map.entry(TranscriptStore.ActivityKind.AWAITING_RETRY, "↻ Retry 2/8 sent · 4s"),
				Map.entry(TranscriptStore.ActivityKind.PREPARING_TOOL, "⣾ Preparing a tool call · 4s"),
				Map.entry(TranscriptStore.ActivityKind.COMPACTING, "⣾ Compacting · 4s"),
				Map.entry(TranscriptStore.ActivityKind.STOPPING, "⣾ Stopping · 4s"));

		for (TranscriptStore.ActivityKind kind : TranscriptStore.ActivityKind.values()) {
			TranscriptStore.Activity activity = new TranscriptStore.Activity(
					kind, "place_blocks", NOW - 4_200, NOW + 11_200, 2, 8);
			String shown = HudStatus.select(List.of(tab(1, "Session 1", activity)), 1, NOW, "G")
					.map(HudStatus.Display::text)
					.orElse("");

			assertEquals(expected.get(kind), shown, kind.name());
		}
	}

	@Test
	void shortActivitiesAreNotTimed() {
		TranscriptStore.Activity compacting = new TranscriptStore.Activity(
				TranscriptStore.ActivityKind.COMPACTING, "", NOW - 1_500, 0, 0, 0);

		assertEquals("⣾ Compacting", text(List.of(tab(1, "Session 1", compacting)), 1));
	}

	@Test
	void overdueRetrySaysItIsRetrying() {
		TranscriptStore.Activity retry = new TranscriptStore.Activity(
				TranscriptStore.ActivityKind.RETRYING, "Rate limited.", NOW - 9_000, NOW - 1, 2, 8);

		assertEquals("↻ Retrying… (2/8)", text(List.of(tab(1, "Session 1", retry)), 1));
	}

	@Test
	void backgroundApprovalBeatsActiveWorkingTab() {
		HudStatus.Display display = select(
				List.of(working(1, "Tower"), approval(2, "Castle roof", "fill_box")), 1);

		assertEquals("! Castle roof: Approve fill_box · press G · +1", display.text());
		assertEquals(HudStatus.Tone.APPROVAL, display.tone());
	}

	@Test
	void retryingBeatsWorkingWhichBeatsStopping() {
		HudStatus.TabSnapshot stopping = tab(1, "A", activity(TranscriptStore.ActivityKind.STOPPING));
		HudStatus.TabSnapshot working = working(2, "B");
		HudStatus.TabSnapshot retrying = tab(3, "C", activity(TranscriptStore.ActivityKind.AWAITING_RETRY));

		assertEquals(HudStatus.Tone.WORKING, select(List.of(stopping, working), 1).tone());
		assertEquals(HudStatus.Tone.RETRYING, select(List.of(stopping, working, retrying), 2).tone());
	}

	@Test
	void tiesPreferTheActiveTabThenTabOrder() {
		List<HudStatus.TabSnapshot> tabs = List.of(working(1, "A"), working(2, "B"), working(3, "C"));

		assertEquals("B", select(tabs, 2).title());
		assertEquals("A", select(tabs, 99).title());
	}

	@Test
	void titleAndOtherTabCountAppearOnlyWithMultipleTabs() {
		assertEquals("⣾ Thinking · 4s", text(List.of(working(1, "Castle roof")), 1));
		assertEquals("⣾ Castle roof: Thinking · 4s", text(List.of(working(1, "Castle roof"), idle(2, "B")), 1));
		assertEquals("⣾ Castle roof: Thinking · 4s · +1",
				text(List.of(working(1, "Castle roof"), working(2, "B"), idle(3, "C")), 1));
	}

	@Test
	void busyButIdleTabWithoutApprovalIsSkipped() {
		HudStatus.TabSnapshot busy = new HudStatus.TabSnapshot(
				1, "A", true, TranscriptStore.Activity.IDLE, false, "");

		assertTrue(HudStatus.select(List.of(busy), 1, NOW, "G").isEmpty());
		assertEquals("B", select(List.of(busy, working(2, "B")), 1).title());
	}

	@Test
	void pendingApprovalShowsWhateverTheActivity() {
		HudStatus.TabSnapshot tab = new HudStatus.TabSnapshot(
				1, "A", true, TranscriptStore.Activity.IDLE, true, "fill_box");

		assertEquals("! Approve fill_box · press G", text(List.of(tab), 1));
	}

	@Test
	void approvalUsesTheReboundKey() {
		List<HudStatus.TabSnapshot> tabs = List.of(approval(1, "A", "fill_box"));

		assertEquals("! Approve fill_box · press Right Shift",
				HudStatus.select(tabs, 1, NOW, "Right Shift").orElseThrow().text());
		assertEquals("! Approve fill_box · open /anvil",
				HudStatus.select(tabs, 1, NOW, "").orElseThrow().text());
	}

	@Test
	void narrowWidthClipsTheTitleBeforeTheStatus() {
		HudStatus.Display display = select(List.of(working(1, "Castle roof"), working(2, "B")), 1);

		assertEquals(display.text(), display.fit(100, String::length));
		assertEquals("⣾ Cast...: Thinking · 4s · +1", display.fit(29, String::length));
		assertEquals("⣾ Thinking · 4s · +1", display.fit(20, String::length));
		assertEquals("⣾ Think... · +1", display.fit(15, String::length));
	}

	@Test
	void narrowApprovalClipsTheToolNameBeforeTheKeyHint() {
		HudStatus.Display display = select(List.of(approval(1, "A", "replace_region")), 1);

		assertEquals("! Approve rep... · press G", display.fit(26, String::length));
	}

	@Test
	void recentCompletionAndFailureNoticesShowUntilExpired() {
		List<HudStatus.TabSnapshot> tabs = List.of(idle(1, "Castle roof"));
		HudStatus.RecentNotice finished = new HudStatus.RecentNotice(1, Notice.Kind.FINISHED, NOW + 5_000);
		HudStatus.RecentNotice failed = new HudStatus.RecentNotice(1, Notice.Kind.FAILED, NOW + 5_000);
		HudStatus.RecentNotice paused = new HudStatus.RecentNotice(1, Notice.Kind.PAUSED, NOW + 5_000);
		HudStatus.RecentNotice expired = new HudStatus.RecentNotice(1, Notice.Kind.FINISHED, NOW);

		HudStatus.Display done = HudStatus.select(tabs, List.of(finished), 1, NOW, "G").orElseThrow();
		assertEquals("✓ Finished", done.text());
		assertEquals(HudStatus.Tone.FINISHED, done.tone());

		HudStatus.Display fail = HudStatus.select(tabs, List.of(failed), 1, NOW, "G").orElseThrow();
		assertEquals("✕ Failed", fail.text());
		assertEquals(HudStatus.Tone.FAILED, fail.tone());

		HudStatus.Display pause = HudStatus.select(tabs, List.of(paused), 1, NOW, "G").orElseThrow();
		assertEquals("! Paused at the step limit · press G", pause.text());
		assertEquals(HudStatus.Tone.APPROVAL, pause.tone());

		assertTrue(HudStatus.select(tabs, List.of(expired), 1, NOW, "G").isEmpty());
	}

	@Test
	void activeWorkAndApprovalBeatRecentCompletionNotice() {
		HudStatus.RecentNotice finished = new HudStatus.RecentNotice(1, Notice.Kind.FINISHED, NOW + 5_000);
		List<HudStatus.TabSnapshot> workingTabs = List.of(idle(1, "Done"), working(2, "Tower"));

		assertEquals(HudStatus.Tone.WORKING,
				HudStatus.select(workingTabs, List.of(finished), 1, NOW, "G").orElseThrow().tone());

		HudStatus.RecentNotice failed = new HudStatus.RecentNotice(1, Notice.Kind.FAILED, NOW + 5_000);
		assertEquals(HudStatus.Tone.FAILED,
				HudStatus.select(workingTabs, List.of(failed), 1, NOW, "G").orElseThrow().tone());

		List<HudStatus.TabSnapshot> approvalTabs = List.of(idle(1, "Done"), approval(2, "Tower", "fill_box"));
		assertEquals(HudStatus.Tone.APPROVAL,
				HudStatus.select(approvalTabs, List.of(failed), 1, NOW, "G").orElseThrow().tone());
	}

	@Test
	void startingToRunHidesOldNoticeForThatTab() {
		HudStatus.RecentNotice finished = new HudStatus.RecentNotice(1, Notice.Kind.FINISHED, NOW + 5_000);
		HudStatus.Display display = HudStatus.select(
				List.of(working(1, "Tower")), List.of(finished), 1, NOW, "G").orElseThrow();

		assertEquals("⣾ Thinking · 4s", display.text());
		assertEquals(HudStatus.Tone.WORKING, display.tone());
	}

	private static HudStatus.Display select(List<HudStatus.TabSnapshot> tabs, int activeId) {
		return HudStatus.select(tabs, activeId, NOW, "G").orElseThrow();
	}

	private static String text(List<HudStatus.TabSnapshot> tabs, int activeId) {
		return select(tabs, activeId).text();
	}

	private static TranscriptStore.Activity activity(TranscriptStore.ActivityKind kind) {
		return new TranscriptStore.Activity(kind, "", NOW - 4_200, 0, 1, 8);
	}

	private static HudStatus.TabSnapshot tab(int id, String title, TranscriptStore.Activity activity) {
		return new HudStatus.TabSnapshot(id, title, !activity.isIdle(), activity, false, "");
	}

	private static HudStatus.TabSnapshot idle(int id, String title) {
		return tab(id, title, TranscriptStore.Activity.IDLE);
	}

	private static HudStatus.TabSnapshot working(int id, String title) {
		return tab(id, title, activity(TranscriptStore.ActivityKind.THINKING));
	}

	private static HudStatus.TabSnapshot approval(int id, String title, String toolName) {
		return new HudStatus.TabSnapshot(
				id, title, true, activity(TranscriptStore.ActivityKind.WAITING_APPROVAL), true, toolName);
	}
}
