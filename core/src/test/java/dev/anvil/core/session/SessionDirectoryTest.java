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
		assertEquals(1, directory.list().unreadable());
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
}
