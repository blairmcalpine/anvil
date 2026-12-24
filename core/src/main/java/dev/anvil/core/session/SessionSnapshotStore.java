package dev.anvil.core.session;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Reads and writes one conversation file: canonical {@link Message} history plus its {@link SavedSession} header.
 *
 * <p>Binary {@link ContentBlock.Image} payloads are replaced with lightweight text placeholders
 * on save so snapshot files stay tiny. Gemini {@code thoughtSignature} values on tool calls
 * are preserved verbatim so resumed sessions remain protocol-valid.
 */
public final class SessionSnapshotStore {

	// Nulls are kept so tool arguments come back exactly as the model sent them; reasoning blocks are bound to them.
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().serializeNulls().create();
	private static final String OMITTED_IMAGE_TEXT = "[Earlier image omitted on save]";
	private static final int SCHEMA_VERSION = 2;

	private SessionSnapshotStore() {}

	public static void save(Path path, List<Message> messages) throws IOException {
		Objects.requireNonNull(messages, "messages must not be null");
		JsonObject root = new JsonObject();
		root.addProperty("version", SCHEMA_VERSION);
		root.add("messages", encodeMessages(messages));
		writeAtomically(path, root);
	}

	public static void save(Path path, SavedSession session) throws IOException {
		Objects.requireNonNull(session, "session must not be null");
		JsonObject root = new JsonObject();
		root.addProperty("version", SCHEMA_VERSION);
		root.addProperty("id", session.id());
		root.addProperty("title", session.title());
		root.addProperty("created", session.created().toString());
		root.addProperty("updated", session.updated().toString());
		root.addProperty("interrupted", session.interrupted());
		root.add("messages", encodeMessages(session.messages()));
		writeAtomically(path, root);
	}

	/** Writes through a temp file, so a crash leaves either the old content or the new, never half of one. */
	static void writeAtomically(Path path, JsonObject root) throws IOException {
		Objects.requireNonNull(path, "path must not be null");
		Path parent = path.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		Path temp = Files.createTempFile(parent != null ? parent : Path.of("."), "session-", ".tmp");
		try {
			Files.writeString(temp, GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
			try {
				Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException e) {
			Files.deleteIfExists(temp);
			throw e;
		}
	}

	private static JsonArray encodeMessages(List<Message> messages) {
		JsonArray arr = new JsonArray();
		for (Message msg : messages) {
			JsonObject mObj = new JsonObject();
			mObj.addProperty("role", msg.role().name());
			mObj.addProperty("timestamp", msg.timestamp().toString());
			JsonArray blocks = new JsonArray();
			for (ContentBlock block : msg.blocks()) {
				blocks.add(encodeBlock(block));
			}
			mObj.add("blocks", blocks);
			arr.add(mObj);
		}
		return arr;
	}

	/** The history in a snapshot file; empty when the file is missing or blank. */
	public static List<Message> load(Path path) throws IOException {
		JsonObject root = read(path);
		return root == null ? List.of() : decodeMessages(path, root);
	}

	/**
	 * Loads a session file. Files from before sessions had a header take their id from the file name and
	 * the rest from the history.
	 *
	 * @throws IOException if the file is missing or is not a readable conversation
	 */
	public static SavedSession loadSession(Path path) throws IOException {
		JsonObject root = read(path);
		if (root == null || !root.has("messages")) {
			throw new IOException("No conversation in " + path);
		}
		List<Message> messages = decodeMessages(path, root);
		String fileName = path.getFileName().toString();
		String id = fileName.substring(0, fileName.lastIndexOf('.'));
		try {
			Instant first = messages.isEmpty() ? Instant.EPOCH : messages.getFirst().timestamp();
			Instant last = messages.isEmpty() ? Instant.EPOCH : messages.getLast().timestamp();
			return new SavedSession(
					id,
					root.has("title") ? root.get("title").getAsString() : SessionHistory.title(messages),
					root.has("created") ? Instant.parse(root.get("created").getAsString()) : first,
					root.has("updated") ? Instant.parse(root.get("updated").getAsString()) : last,
					root.has("interrupted")
							? root.get("interrupted").getAsBoolean()
							: SessionHistory.looksUnfinished(messages),
					messages);
		} catch (RuntimeException e) {
			throw new IOException("Failed to parse session " + path + ": " + e.getMessage(), e);
		}
	}

	private static JsonObject read(Path path) throws IOException {
		Objects.requireNonNull(path, "path must not be null");
		if (!Files.exists(path)) {
			return null;
		}
		String raw = Files.readString(path, StandardCharsets.UTF_8);
		if (raw.isBlank()) {
			return null;
		}
		try {
			JsonElement parsed = JsonParser.parseString(raw);
			if (!parsed.isJsonObject()) {
				throw new IOException("Session snapshot is not a JSON object: " + path);
			}
			return parsed.getAsJsonObject();
		} catch (com.google.gson.JsonParseException e) {
			throw new IOException("Failed to parse session snapshot " + path + ": " + e.getMessage(), e);
		}
	}

	private static List<Message> decodeMessages(Path path, JsonObject root) throws IOException {
		if (!root.has("messages") || !root.get("messages").isJsonArray()) {
			return List.of();
		}
		try {
			List<Message> result = new ArrayList<>();
			for (JsonElement elem : root.getAsJsonArray("messages")) {
				if (!elem.isJsonObject()) {
					continue;
				}
				JsonObject mObj = elem.getAsJsonObject();
				if (!mObj.has("role") || !mObj.get("role").isJsonPrimitive()) {
					continue;
				}
				Role role = Role.valueOf(mObj.get("role").getAsString());
				Instant ts = (mObj.has("timestamp") && mObj.get("timestamp").isJsonPrimitive())
						? Instant.parse(mObj.get("timestamp").getAsString())
						: Instant.now();
				List<ContentBlock> blocks = new ArrayList<>();
				if (mObj.has("blocks") && mObj.get("blocks").isJsonArray()) {
					for (JsonElement bElem : mObj.getAsJsonArray("blocks")) {
						if (bElem.isJsonObject()) {
							blocks.add(decodeBlock(bElem.getAsJsonObject()));
						}
					}
				}
				result.add(new Message(role, blocks, ts));
			}
			return List.copyOf(result);
		} catch (RuntimeException e) {
			// Any malformed field, so that one damaged file is reported instead of crashing the caller.
			throw new IOException("Failed to parse session snapshot " + path + ": " + e.getMessage(), e);
		}
	}

	public static void deleteIfExists(Path path) throws IOException {
		Objects.requireNonNull(path, "path must not be null");
		Files.deleteIfExists(path);
	}

	private static JsonObject encodeBlock(ContentBlock block) {
		JsonObject obj = new JsonObject();
		switch (block) {
			case ContentBlock.Text t -> {
				obj.addProperty("type", "text");
				obj.addProperty("text", t.text());
				if (!t.phase().isEmpty()) {
					obj.addProperty("phase", t.phase());
				}
			}
			case ContentBlock.Thinking t -> {
				obj.addProperty("type", "thinking");
				obj.addProperty("text", t.text());
				obj.addProperty("signature", t.signature());
				obj.addProperty("redactedData", t.redactedData());
				obj.addProperty("binding", t.binding());
			}
			case ContentBlock.Image img -> {
				// Strip binary image data so session files stay compact.
				obj.addProperty("type", "text");
				obj.addProperty("text", OMITTED_IMAGE_TEXT);
			}
			case ContentBlock.ToolCall c -> {
				obj.addProperty("type", "tool_call");
				obj.addProperty("id", c.id());
				obj.addProperty("name", c.name());
				obj.add("arguments", c.arguments());
				if (!c.thoughtSignature().isEmpty()) {
					obj.addProperty("thoughtSignature", c.thoughtSignature());
				}
			}
			case ContentBlock.ToolResult r -> {
				obj.addProperty("type", "tool_result");
				obj.addProperty("toolCallId", r.toolCallId());
				obj.addProperty("toolName", r.toolName());
				obj.addProperty("content", r.content());
				obj.addProperty("isError", r.isError());
			}
		}
		return obj;
	}

	private static ContentBlock decodeBlock(JsonObject obj) {
		String type = obj.get("type").getAsString();
		return switch (type) {
			case "text" -> new ContentBlock.Text(
					obj.has("text") ? obj.get("text").getAsString() : "",
					obj.has("phase") ? obj.get("phase").getAsString() : ""
			);
			case "thinking" -> new ContentBlock.Thinking(
					obj.has("text") ? obj.get("text").getAsString() : "",
					obj.has("signature") ? obj.get("signature").getAsString() : "",
					obj.has("redactedData") ? obj.get("redactedData").getAsString() : "",
					obj.has("binding") ? obj.get("binding").getAsString() : ""
			);
			case "tool_call" -> new ContentBlock.ToolCall(
					obj.get("id").getAsString(),
					obj.get("name").getAsString(),
					obj.has("arguments") && obj.get("arguments").isJsonObject()
							? obj.getAsJsonObject("arguments")
							: new JsonObject(),
					obj.has("thoughtSignature") ? obj.get("thoughtSignature").getAsString() : ""
			);
			case "tool_result" -> new ContentBlock.ToolResult(
					obj.get("toolCallId").getAsString(),
					obj.get("toolName").getAsString(),
					obj.has("content") ? obj.get("content").getAsString() : "",
					obj.has("isError") && obj.get("isError").getAsBoolean()
			);
			default -> throw new IllegalArgumentException("Unknown ContentBlock type in session snapshot: " + type);
		};
	}
}
