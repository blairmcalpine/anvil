package dev.anvil.mod.ui;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import dev.anvil.core.tool.ToolResult;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ToolResultsTest {

	private final TranscriptStore store = new TranscriptStore();

	@Test
	void jsonReadsAsIndentedFields() {
		assertEquals(
				"count: 2\ntags: [a, … +1 more]\nmessages:\n  - source=server  text=Filled 8 blocks\n  … +1 more",
				ReadableJson.format(
						"{\"count\":2,\"tags\":[\"a\",\"b\"],\"messages\":[{\"source\":\"server\","
								+ "\"text\":\"Filled 8 blocks\"},{\"source\":\"server\",\"text\":\"ok\"}]}",
						1));
		assertEquals("commands:\n  - say a\n  - say b",
				ReadableJson.format(json("{\"commands\":[\"say a\",\"say b\"]}"), ReadableJson.ALL_ITEMS));
		assertEquals("plain text", ReadableJson.format("plain text", 5));
		assertEquals("{\"clipped", ReadableJson.format("{\"clipped", 5));
	}

	@Test
	void writeToolsSayHowManyBlocksTheyChange() {
		assertEquals("27 blocks · stone", call("fill_box",
				"{\"x1\":0,\"y1\":0,\"z1\":0,\"x2\":2,\"y2\":2,\"z2\":2,\"block\":\"minecraft:stone\"}"));
		assertEquals("26 blocks · stone", call("fill_box",
				"{\"x1\":0,\"y1\":0,\"z1\":0,\"x2\":2,\"y2\":2,\"z2\":2,\"block\":\"stone\",\"mode\":\"outline\"}"));
		assertEquals("up to 1 block · air", call("fill_box",
				"{\"x1\":0,\"y1\":0,\"z1\":0,\"x2\":0,\"y2\":0,\"z2\":0,\"block\":\"air\",\"mode\":\"keep\"}"));
		assertEquals("3 blocks", call("build_blueprint", "{\"layers\":[[\"# #\",\" # \"]]}"));
		assertEquals("2 commands", call("run_commands", "{\"commands\":[\"say a\",\"say b\"]}"));
		assertEquals("", call("write_region", "{}"));
	}

	@Test
	void lookupsSayWhatTheyFoundAndFailuresSayWhy() {
		assertEquals("oak_log at 1, 2, -3", ToolSummary.ofResult("get_block_at",
				ToolResult.ok("{\"x\":1,\"y\":2,\"z\":-3,\"block\":\"minecraft:oak_log\"}"), "x=1"));
		assertEquals("Permission denied", ToolSummary.ofResult("fill_box",
				ToolResult.error("Permission denied\nmore"), "27 blocks"));
		assertEquals("x=1", ToolSummary.ofResult("get_block_at", ToolResult.ok("{}"), "x=1"));
	}

	@Test
	void finishedLookupsShareOneRow() {
		finish("a", "get_block_at", ToolResult.ok("one"));
		store.finishReasoning(2_000);
		finish("b", "get_block_at", ToolResult.ok("two"));
		finish("c", "get_inventory", ToolResult.ok("three"));

		List<TranscriptGrouping.Block> blocks = TranscriptGrouping.group(store.snapshotEntries());

		assertEquals(1, blocks.size());
		assertEquals("▸ ✓ 3 lookups · get_block_at ×2, get_inventory · 15ms",
				TranscriptGrouping.header(blocks.getFirst(), false));
		long key = blocks.getFirst().key();
		finish("d", "get_inventory", ToolResult.ok("four"));
		assertEquals(key, TranscriptGrouping.group(store.snapshotEntries()).getFirst().key());
	}

	@Test
	void failuresRunningCallsAndWritesAreNeverFolded() {
		finish("a", "get_block_at", ToolResult.ok("one"));
		finish("b", "get_block_at", ToolResult.error("nope"));
		finish("c", "get_block_at", ToolResult.ok("two"));
		finish("d", "fill_box", ToolResult.ok("three"));
		finish("e", "get_block_at", ToolResult.ok("four"));
		store.finishReasoning(2_000);
		store.startTool("f", "get_block_at", new JsonObject());

		List<TranscriptGrouping.Block> blocks = TranscriptGrouping.group(store.snapshotEntries());

		assertEquals(store.snapshotEntries().size(), blocks.size());
		assertFalse(blocks.stream().anyMatch(TranscriptGrouping.Block::isGroup));
	}

	private void finish(String id, String tool, ToolResult result) {
		store.startTool(id, tool, new JsonObject());
		store.finishTool(id, tool, result, 5);
	}

	private String call(String tool, String args) {
		return ToolSummary.ofCall(tool, json(args));
	}

	private static JsonObject json(String text) {
		return JsonParser.parseString(text).getAsJsonObject();
	}
}
