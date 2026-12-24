package dev.anvil.core.session;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonSerializer;

import dev.anvil.core.agent.AgentEvent;
import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.provider.ProviderException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Append-only JSONL session log (pi-style).
 * Player messages and agent events are persisted one JSON line each, so runs can be inspected or debugged
 * without a database. Streamed deltas are left out (the finished history has the text), as are image bytes
 * and API keys.
 */
public final class SessionLog implements AutoCloseable {

	private static final Logger LOG = Logger.getLogger(SessionLog.class.getName());
	private static final Gson GSON = new GsonBuilder()
			.registerTypeAdapter(ContentBlock.Image.class, (JsonSerializer<ContentBlock.Image>) (image, type, context) -> {
				JsonObject out = new JsonObject();
				out.addProperty("mimeType", image.mimeType());
				out.addProperty("base64Data", "[omitted " + image.base64Data().length() + " chars]");
				return out;
			})
			.create();
	private final Path filePath;
	private final Supplier<? extends Collection<String>> apiKeys;

	public SessionLog(Path filePath) {
		this(filePath, List::of);
	}

	/**
	 * @param apiKeys blanked out wherever they would appear. Asked for on every write, since the player can
	 *     switch provider while this log is open.
	 */
	public SessionLog(Path filePath, Supplier<? extends Collection<String>> apiKeys) {
		this.filePath = Objects.requireNonNull(filePath, "filePath must not be null");
		this.apiKeys = Objects.requireNonNull(apiKeys, "apiKeys must not be null");
	}

	public Path filePath() {
		return filePath;
	}

	public void append(AgentEvent event) {
		Objects.requireNonNull(event, "event must not be null");
		if (event instanceof AgentEvent.TextDelta || event instanceof AgentEvent.ReasoningDelta) {
			return;
		}
		write(event.type(), GSON.toJsonTree(event));
	}

	public void userMessage(String text) {
		JsonObject data = new JsonObject();
		data.addProperty("text", ProviderException.redactSecrets(text, ""));
		write("user_message", data);
	}

	private synchronized void write(String type, JsonElement data) {
		JsonObject line = new JsonObject();
		line.addProperty("ts", Instant.now().toString());
		line.addProperty("type", type);
		line.add("data", data);
		String json = GSON.toJson(line);
		for (String apiKey : apiKeys.get()) {
			if (!apiKey.isBlank()) {
				json = json.replace(apiKey, "[REDACTED]");
			}
		}
		try {
			Path parent = filePath.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Files.writeString(
					filePath,
					json + "\n",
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
