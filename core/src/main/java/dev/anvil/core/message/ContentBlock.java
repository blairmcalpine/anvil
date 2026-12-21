package dev.anvil.core.message;

import com.google.gson.JsonObject;

import java.util.Objects;

/**
 * Canonical content blocks used internally by the harness.
 * Provider adapters translate to/from their native wire formats so provider-specific
 * JSON never leaks into the agent loop, tools, or session logs.
 */
public sealed interface ContentBlock
		permits ContentBlock.Text, ContentBlock.Image, ContentBlock.ToolCall, ContentBlock.ToolResult {

	record Text(String text) implements ContentBlock {
		public Text {
			text = text == null ? "" : text;
		}
	}

	/**
	 * Base64-encoded image attachment (e.g. a live Minecraft framebuffer screenshot).
	 */
	record Image(String mimeType, String base64Data) implements ContentBlock {
		public Image {
			Objects.requireNonNull(mimeType, "mimeType must not be null");
			Objects.requireNonNull(base64Data, "base64Data must not be null");
			if (mimeType.isBlank()) {
				throw new IllegalArgumentException("mimeType must not be blank");
			}
			if (base64Data.isBlank()) {
				throw new IllegalArgumentException("base64Data must not be blank");
			}
		}
	}

	record ToolCall(String id, String name, JsonObject arguments, String thoughtSignature) implements ContentBlock {
		public ToolCall {
			Objects.requireNonNull(id, "id must not be null");
			Objects.requireNonNull(name, "name must not be null");
			if (name.isBlank()) {
				throw new IllegalArgumentException("name must not be blank");
			}
			arguments = arguments == null ? new JsonObject() : arguments.deepCopy();
			thoughtSignature = thoughtSignature == null ? "" : thoughtSignature;
		}

		public ToolCall(String id, String name, JsonObject arguments) {
			this(id, name, arguments, "");
		}

		@Override
		public JsonObject arguments() {
			return arguments.deepCopy();
		}
	}

	record ToolResult(String toolCallId, String toolName, String content, boolean isError) implements ContentBlock {
		public ToolResult {
			Objects.requireNonNull(toolCallId, "toolCallId must not be null");
			Objects.requireNonNull(toolName, "toolName must not be null");
			content = content == null ? "" : content;
		}
	}
}
