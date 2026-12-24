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
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Saves and restores canonical {@link Message} history across Minecraft restarts.
 *
 * <p>Binary {@link ContentBlock.Image} payloads are replaced with lightweight text placeholders
 * on save so snapshot files stay tiny. Gemini {@code thoughtSignature} values on tool calls
 * are preserved verbatim so resumed sessions remain protocol-valid.
 */
public final class SessionSnapshotStore {

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final String OMITTED_IMAGE_TEXT = "[Earlier image omitted on save]";
	private static final int SCHEMA_VERSION = 1;

	private SessionSnapshotStore() {}

	public static void save(Path path, List<Message> messages) throws IOException {
		Objects.requireNonNull(path, "path must not be null");
		Objects.requireNonNull(messages, "messages must not be null");

		JsonObject root = new JsonObject();
		root.addProperty("version", SCHEMA_VERSION);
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
		root.add("messages", arr);

		Path parent = path.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		Path temp = Files.createTempFile(parent != null ? parent : Path.of("."), "latest-session-", ".tmp");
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

	public static List<Message> load(Path path) throws IOException {
		Objects.requireNonNull(path, "path must not be null");
		if (!Files.exists(path)) {
			return List.of();
		}
		String raw = Files.readString(path, StandardCharsets.UTF_8);
		if (raw.isBlank()) {
			return List.of();
		}
		try {
			JsonElement parsed = JsonParser.parseString(raw);
			if (!parsed.isJsonObject()) {
				throw new IOException("Session snapshot is not a JSON object: " + path);
			}
			JsonObject root = parsed.getAsJsonObject();
			if (!root.has("messages") || !root.get("messages").isJsonArray()) {
				return List.of();
			}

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
		} catch (com.google.gson.JsonParseException | IllegalArgumentException | DateTimeParseException e) {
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
