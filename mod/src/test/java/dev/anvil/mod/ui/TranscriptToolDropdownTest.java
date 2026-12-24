package dev.anvil.mod.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.tool.ToolResult;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranscriptToolDropdownTest {

	@Test
	void headerSummarisesStatusAndImagesWithoutResultText() {
		TranscriptStore store = new TranscriptStore();
		JsonObject args = new JsonObject();
		args.addProperty("preset", "overview");
		args.add("hide", new JsonArray());
		args.addProperty("cutY", 70);
		store.startTool("c1", "render_region", args);
		assertEquals("▸ … render_region  preset=overview cutY=70", header(store, 0, false));

		ContentBlock.Image image = new ContentBlock.Image("image/png", "AAAA");
		store.finishTool("c1", "render_region", ToolResult.okWithImages("secret output", List.of(image)), 1_234);

		assertEquals("▸ ✓ render_region  preset=overview cutY=70 · 1.2s · 1 img", header(store, 0, false));
		assertEquals("▾ ✓ render_region  preset=overview cutY=70 · 1.2s · 1 img", header(store, 0, true));

		store.startTool("c2", "get_inventory", new JsonObject());
		store.finishTool("c2", "get_inventory", ToolResult.error("nope"), 7);
		assertEquals("▸ ✕ get_inventory  nope · 7ms", header(store, 1, false));
	}

	@Test
	void argSummaryKeepsTheFirstScalarsAndShortensLongValues() {
		assertEquals("a=1 b=xyz c=true", TranscriptLayout.argSummary("{\"a\":1,\"b\":\"xyz\",\"c\":true,\"d\":2}"));
		assertEquals("id=" + "x".repeat(24) + "…", TranscriptLayout.argSummary("{\"id\":\"" + "x".repeat(30) + "\"}"));
		assertEquals("", TranscriptLayout.argSummary("{\"clipped\":\"abc... [truncated]"));
		assertEquals("", TranscriptLayout.argSummary(""));
	}

	@Test
	void durationsReadLikeElapsedTime() {
		assertEquals("950ms", TranscriptLayout.formatDuration(950));
		assertEquals("12.0s", TranscriptLayout.formatDuration(12_000));
		assertEquals("2m 5s", TranscriptLayout.formatDuration(125_000));
	}

	@Test
	void resultsAttachByCallIdAndKeepExpandedState() {
		TranscriptStore store = new TranscriptStore();
		JsonObject args = new JsonObject();
		args.addProperty("x", 1);
		store.startTool("c1", "get_block_at", args);
		store.startTool("c2", "get_block_at", new JsonObject());
		long firstId = store.snapshotEntries().get(0).id();
		assertTrue(store.snapshotExpanded().isEmpty());
		store.toggleExpanded(firstId);

		store.finishTool("c1", "get_block_at", ToolResult.error("nope"), 3);

		TranscriptStore.Entry first = store.snapshotEntries().get(0);
		assertEquals(firstId, first.id());
		assertEquals("x: 1", first.tool().args());
		assertEquals(TranscriptStore.ToolStatus.ERROR, first.tool().status());
		assertEquals(TranscriptStore.ToolStatus.RUNNING, store.snapshotEntries().get(1).tool().status());
		assertEquals(Set.of(firstId), store.snapshotExpanded());

		assertFalse(store.toggleExpanded(firstId));
		assertTrue(store.snapshotExpanded().isEmpty());
	}

	@Test
	void clearForgetsExpandedState() {
		TranscriptStore store = new TranscriptStore();
		store.startTool("c1", "get_inventory", new JsonObject());
		store.toggleExpanded(store.snapshotEntries().get(0).id());

		store.clear();

		assertTrue(store.snapshotExpanded().isEmpty());
	}

	@Test
	void finishWithoutStartAppendsFinishedEntry() {
		TranscriptStore store = new TranscriptStore();

		store.finishTool("c1", "get_inventory", ToolResult.ok("empty"), 5);

		assertEquals(1, store.snapshotEntries().size());
		TranscriptStore.Entry entry = store.snapshotEntries().get(0);
		assertEquals("empty", entry.detail());
		assertEquals(new TranscriptStore.ToolCall("c1", "", TranscriptStore.ToolStatus.OK, 5), entry.tool());
	}

	@Test
	void reusedCallIdCompletesOnlyTheRunningEntry() {
		TranscriptStore store = new TranscriptStore();
		store.startTool("c1", "get_inventory", new JsonObject());
		store.finishTool("c1", "get_inventory", ToolResult.ok("first"), 1);
		store.startTool("c1", "get_inventory", new JsonObject());

		store.finishTool("c1", "get_inventory", ToolResult.ok("second"), 2);

		List<TranscriptStore.Entry> entries = store.snapshotEntries();
		assertEquals(2, entries.size());
		assertEquals("first", entries.get(0).detail());
		assertEquals("second", entries.get(1).detail());
	}

	@Test
	void evictionForgetsExpandedState() {
		TranscriptStore store = new TranscriptStore();
		store.startTool("c1", "get_inventory", new JsonObject());
		long id = store.snapshotEntries().get(0).id();
		store.toggleExpanded(id);

		for (int i = 0; i < 299; i++) {
			store.add(TranscriptStore.EntryKind.SYSTEM, "line " + i);
		}
		assertEquals(Set.of(id), store.snapshotExpanded());

		store.add(TranscriptStore.EntryKind.SYSTEM, "one too many");

		assertEquals(300, store.snapshotEntries().size());
		assertTrue(store.snapshotExpanded().isEmpty());
	}

	@Test
	void imagePruningKeepsToolMetadata() {
		TranscriptStore store = new TranscriptStore();
		ContentBlock.Image image = new ContentBlock.Image("image/png", "AAAA");
		store.finishTool("c1", "render_region", ToolResult.okWithImages("old", List.of(image)), 7);
		TranscriptStore.Entry before = store.snapshotEntries().get(0);

		store.finishTool("c2", "render_region", ToolResult.okWithImages(
				"new", Collections.nCopies(TranscriptStore.MAX_RETAINED_IMAGES, image)), 8);

		TranscriptStore.Entry pruned = store.snapshotEntries().get(0);
		assertTrue(pruned.images().isEmpty());
		assertEquals(before.tool(), pruned.tool());
		assertEquals("old", pruned.detail());
	}

	@Test
	void addRejectsToolEntries() {
		TranscriptStore store = new TranscriptStore();

		assertThrows(IllegalArgumentException.class,
				() -> store.add(TranscriptStore.EntryKind.TOOL, "get_inventory"));
		assertTrue(store.snapshotEntries().isEmpty());
	}

	// Scroll cases use a 100px view and 11px headers.

	@Test
	void expandingLastEntryKeepsFollowingTail() {
		// 200px of content, header at the bottom, 55px of detail appears.
		assertEquals(0, TranscriptLayout.offsetAfterToggle(true, 100, 189, 255, 100, 155));
	}

	@Test
	void expandingAboveTailKeepsFollowingWhileHeaderStaysVisible() {
		assertEquals(0, TranscriptLayout.offsetAfterToggle(true, 100, 170, 236, 100, 155));
	}

	@Test
	void expandingTallEntryAtTailStopsAtItsHeader() {
		// 300px of detail cannot fit, so the header lands at the top of the view.
		int offset = TranscriptLayout.offsetAfterToggle(true, 100, 189, 500, 100, 400);
		assertEquals(400 - 189, offset);
	}

	@Test
	void expandingBottomRowWhileScrolledUpRevealsBody() {
		// Header is the lowest visible row (scrollTop 100, header at 189), with more content below.
		int offset = TranscriptLayout.offsetAfterToggle(false, 100, 189, 255, 100, 400);
		assertEquals(400 - (255 - 100), offset);
	}

	@Test
	void expandingEntryThatAlreadyFitsDoesNotScroll() {
		assertEquals(300, TranscriptLayout.offsetAfterToggle(false, 100, 110, 160, 100, 400));
	}

	@Test
	void collapsingAtTailKeepsFollowing() {
		assertEquals(0, TranscriptLayout.offsetAfterToggle(true, 155, 170, 181, 100, 100));
		// Content that no longer overflows clamps to zero.
		assertEquals(0, TranscriptLayout.offsetAfterToggle(false, 50, 20, 31, 100, 0));
	}

	private static String header(TranscriptStore store, int index, boolean expanded) {
		return TranscriptLayout.toolHeader(store.snapshotEntries().get(index), expanded);
	}
}
