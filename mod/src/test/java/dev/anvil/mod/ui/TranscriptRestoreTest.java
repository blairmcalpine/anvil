package dev.anvil.mod.ui;

import com.google.gson.JsonObject;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.session.SessionHistory;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranscriptRestoreTest {

	@Test
	void showsWhatThePlayerSawWithoutInventingDurations() {
		JsonObject args = new JsonObject();
		args.addProperty("x", 1);
		List<Message> history = List.of(
				Message.user("[Compacted earlier conversation summary]\n- user: hi"),
				Message.user("build a hut"),
				Message.assistant(List.of(
						new ContentBlock.Thinking("plan the hut", "sig", "", ""),
						new ContentBlock.Thinking("", "", "opaque", ""),
						new ContentBlock.Text("On it."),
						new ContentBlock.ToolCall("c1", "render_region", args),
						new ContentBlock.ToolCall("c2", "fill_box", new JsonObject()))),
				new Message(dev.anvil.core.message.Role.TOOL, List.of(
						new ContentBlock.ToolResult("c1", "render_region", "rendered", false),
						new ContentBlock.Text("[Earlier image omitted on save]")), Instant.now()),
				Message.toolResult("c2", "fill_box", "no permission", true),
				Message.assistantText("Done."));
		TranscriptStore store = new TranscriptStore();

		TranscriptRestore.restore(store, history);

		List<TranscriptStore.Entry> entries = store.snapshotEntries();
		assertEquals(List.of(
				TranscriptStore.EntryKind.SYSTEM,
				TranscriptStore.EntryKind.USER,
				TranscriptStore.EntryKind.REASONING,
				TranscriptStore.EntryKind.ASSISTANT,
				TranscriptStore.EntryKind.TOOL,
				TranscriptStore.EntryKind.TOOL,
				TranscriptStore.EntryKind.ASSISTANT), entries.stream().map(TranscriptStore.Entry::kind).toList());
		assertEquals("▸ Thought", TranscriptLayout.thoughtHeader(entries.get(2), false));
		assertEquals("▸ ✓ render_region  x=1", TranscriptLayout.toolHeader(entries.get(4), false));
		assertTrue(entries.get(4).detail().startsWith("[image not kept]"));
		assertEquals(TranscriptStore.ToolStatus.ERROR, entries.get(5).tool().status());
		assertEquals("no permission", entries.get(5).detail());
		assertTrue(store.snapshotExpanded().isEmpty());
	}

	@Test
	void notesAnvilAddedForTheModelAreNotShownAsThePlayersWords() {
		TranscriptStore transcript = new TranscriptStore();
		TranscriptRestore.restore(transcript, List.of(
				Message.user("build a barn"),
				Message.user(SessionHistory.note("The player undid the last request.") + "\n\nmake it red"),
				Message.user(SessionHistory.note("The player undid it.") + "\n\n" + SessionHistory.CONTINUE),
				Message.user(SessionHistory.AUTOMATIC_NOTICE + "Your last response hit the output token limit.")));

		assertEquals(List.of("build a barn", "make it red"),
				transcript.snapshotEntries().stream().map(TranscriptStore.Entry::text).toList());
	}
}
