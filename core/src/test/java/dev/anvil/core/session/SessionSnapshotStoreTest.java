package dev.anvil.core.session;

import com.google.gson.JsonObject;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionSnapshotStoreTest {

	@TempDir
	Path tempDir;

	@Test
	void roundTripsHistoryPreservingThoughtSignatureAndStrippingImages() throws IOException {
		JsonObject args = new JsonObject();
		args.addProperty("radius", 4);
		ContentBlock.ToolCall call = new ContentBlock.ToolCall("c1", "render_region", args, "sig_persist_99");
		ContentBlock.Image shot = new ContentBlock.Image("image/jpeg", "YWJjZGVm");

		List<Message> original = List.of(
				Message.user("Check my cabin"),
				Message.assistant(List.of(call)),
				Message.toolResult("c1", "render_region", "ok", false, List.of(shot))
		);

		Path file = tempDir.resolve("sessions/latest-session.json");
		SessionSnapshotStore.save(file, original);
		List<Message> loaded = SessionSnapshotStore.load(file);

		assertEquals(3, loaded.size());
		assertEquals("Check my cabin", loaded.get(0).plainText());

		ContentBlock.ToolCall restoredCall = (ContentBlock.ToolCall) loaded.get(1).blocks().get(0);
		assertEquals("sig_persist_99", restoredCall.thoughtSignature());
		assertEquals(4, restoredCall.arguments().get("radius").getAsInt());

		// Image payload stripped to a lightweight text placeholder on save.
		assertTrue(loaded.get(2).blocks().get(1) instanceof ContentBlock.Text);

		SessionSnapshotStore.deleteIfExists(file);
		assertTrue(SessionSnapshotStore.load(file).isEmpty());
	}

	@Test
	void roundTripsThinkingBlocks(@TempDir Path dir) throws IOException {
		ContentBlock thinking = new ContentBlock.Thinking("plan", "sig", "enc", "hash");
		ContentBlock interim = new ContentBlock.Text("Looking around.", "commentary");
		Path file = dir.resolve("thinking.json");
		SessionSnapshotStore.save(file, List.of(Message.assistant(List.of(thinking, interim))));

		assertEquals(List.of(thinking, interim), SessionSnapshotStore.load(file).getFirst().blocks());
	}
}
