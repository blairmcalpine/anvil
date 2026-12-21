package dev.anvil.core.session;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import dev.anvil.core.agent.AgentEvent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Append-only JSONL session log (pi-style).
 * Every event emitted by the agent loop is persisted as a single JSON line so runs
 * can be inspected, replayed, or debugged without a database.
 */
public final class SessionLog implements AutoCloseable {

	private static final Logger LOG = Logger.getLogger(SessionLog.class.getName());
	private static final Gson GSON = new Gson();
	private final Path filePath;

	public SessionLog(Path filePath) throws IOException {
		this.filePath = Objects.requireNonNull(filePath, "filePath must not be null");
		Path parent = filePath.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
	}

	public Path filePath() {
		return filePath;
	}

	public synchronized void append(AgentEvent event) {
		Objects.requireNonNull(event, "event must not be null");
		JsonObject line = new JsonObject();
		line.addProperty("ts", Instant.now().toString());
		line.addProperty("type", event.type());
		line.add("data", GSON.toJsonTree(event));
		try {
			Files.writeString(
					filePath,
					GSON.toJson(line) + "\n",
					StandardCharsets.UTF_8,
					StandardOpenOption.CREATE,
					StandardOpenOption.APPEND
			);
		} catch (IOException e) {
			// Best-effort logging: never crash the agent loop, but surface the failure.
			LOG.log(Level.WARNING, "Failed to append event to session log " + filePath, e);
		}
	}

	@Override
	public void close() {
		// Each write is flushed via Files.writeString.
	}
}
