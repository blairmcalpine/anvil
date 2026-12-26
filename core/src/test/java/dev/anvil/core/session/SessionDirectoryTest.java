package dev.anvil.core.session;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionDirectoryTest {

	@TempDir
	Path tempDir;

	@Test
	void roundTripsProviderStateUnchanged() throws IOException {
		JsonObject args = new JsonObject();
		args.add("nbt", JsonNull.INSTANCE);
		args.addProperty("scale", 1.50);
		args.addProperty("name", "<a=b>");
		List<Message> messages = List.of(Message.assistant(List.of(
				new ContentBlock.Thinking("plan", "sig==", "enc==", "hash"),
				new ContentBlock.Text("Looking.", "commentary"),
				new ContentBlock.ToolCall("c1", "look", args, "thought=="))));
		Instant now = Instant.now();
		SavedSession session = new SavedSession("id1", "Look", now, now, true, messages);

		SessionDirectory directory = new SessionDirectory(tempDir);
		directory.save(session);

		SavedSession loaded = directory.load("id1");
		assertEquals(session, loaded);
		ContentBlock.ToolCall call = loaded.messages().getFirst().toolCalls().getFirst();
		assertEquals(args.toString(), call.arguments().toString());
	}

	@Test
	void damagedFieldsAreReportedAsUnreadable() throws IOException {
		Files.writeString(tempDir.resolve("bad.json"),
				"{\"messages\":[{\"role\":\"USER\",\"blocks\":[{\"type\":\"tool_call\"}]}]}");
		SessionDirectory directory = new SessionDirectory(tempDir);

		assertThrows(IOException.class, () -> directory.load("bad"));
		assertEquals(1, directory.loadAll().unreadable());
		assertTrue(Files.exists(tempDir.resolve("bad.json")));
	}

	@Test
	void loadsListedSessionsInTabOrderThenTheRestByCreation() throws IOException {
		SessionDirectory directory = new SessionDirectory(tempDir);
		Instant start = Instant.parse("2026-01-01T00:00:00Z");
		directory.save(session("late", start.plusSeconds(30)));
		directory.save(session("second", start));
		directory.save(session("early", start.plusSeconds(10)));
		directory.save(session("first", start.plusSeconds(20)));
		directory.saveOpenTabs(new SessionDirectory.OpenTabs(List.of("first", "gone", "second"), "second"));

		SessionDirectory.Loaded loaded = directory.loadAll();

		assertEquals(List.of("first", "second", "early", "late"),
				loaded.sessions().stream().map(SavedSession::id).toList());
		assertEquals("second", loaded.active());
		assertEquals(0, loaded.unreadable());
	}

	@Test
	void dataFromEarlierLayoutsIsIgnored() throws IOException {
		SessionSnapshotStore.save(tempDir.resolve("latest-session.json"), List.of(Message.user("old")));
		new SessionDirectory(tempDir.resolve("older")).save(session("older", Instant.now()));
		new SessionDirectory(tempDir.resolve("worlds").resolve("home")).save(session("world", Instant.now()));

		assertEquals(List.of(), new SessionDirectory(tempDir).loadAll().sessions());
		assertTrue(Files.exists(tempDir.resolve("latest-session.json")));
	}

	@Test
	void unansweredToolCallsGetAResultInPlace() {
		Message assistant = Message.assistant(List.of(
				new ContentBlock.ToolCall("c1", "a", new JsonObject()),
				new ContentBlock.ToolCall("c2", "b", new JsonObject())));
		List<Message> history = List.of(
				Message.user("go"), assistant, Message.toolResult("c1", "a", "ok", false), Message.user("steer"));

		List<Message> closed = SessionHistory.closeOpenToolCalls(history);

		assertEquals(List.of(Role.USER, Role.ASSISTANT, Role.TOOL, Role.TOOL, Role.USER),
				closed.stream().map(Message::role).toList());
		assertEquals(closed, SessionHistory.closeOpenToolCalls(history));
		assertEquals(closed, SessionHistory.closeOpenToolCalls(closed));
	}

	private static SavedSession session(String id, Instant created) {
		return new SavedSession(id, id, created, created, false, List.of(Message.user(id)));
	}
}
