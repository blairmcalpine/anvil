package dev.anvil.core.session;

import dev.anvil.core.agent.AgentEvent;
import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.tool.ToolResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionLogTest {

	@TempDir
	Path tempDir;

	@Test
	void logKeepsPlayerMessagesButNotDeltasImagesOrKeys() throws IOException {
		Path file = tempDir.resolve("logs/s.jsonl");
		SessionLog log = new SessionLog(file, () -> List.of("other-key-456", "secret-key-123"));

		log.userMessage("my key is secret-key-123");
		log.append(new AgentEvent.TextDelta("streamed"));
		log.append(new AgentEvent.ReasoningDelta("musing"));
		log.append(new AgentEvent.Error("failed", "sent secret-key-123"));
		log.append(new AgentEvent.ToolCallEnd("c1", "render",
				ToolResult.okWithImages("ok", List.of(new ContentBlock.Image("image/png", "QUJDREVG"))), 3));

		String text = Files.readString(file);
		assertEquals(3, Files.readAllLines(file).size());
		assertTrue(text.contains("user_message"));
		assertTrue(text.contains("image/png"));
		assertFalse(text.contains("QUJDREVG"));
		assertFalse(text.contains("secret-key-123"));
		assertFalse(text.contains("streamed"));
		assertFalse(text.contains("musing"));
	}
}
