package dev.anvil.core.message;

import com.google.gson.JsonObject;

import java.util.Objects;

/**
 * Canonical content blocks used internally by the harness.
 * Provider adapters translate to/from their native wire formats so provider-specific
 * JSON never leaks into the agent loop, tools, or session logs.
 */
public sealed interface ContentBlock permits ContentBlock.Text, ContentBlock.ToolCall, ContentBlock.ToolResult {

	record Text(String text) implements ContentBlock {
		public Text {
			text = text == null ? "" : text;
		}
	}

	record ToolCall(String id, String name, JsonObject arguments) implements ContentBlock {
		public ToolCall {
			Objects.requireNonNull(id, "id must not be null");
			Objects.requireNonNull(name, "name must not be null");
			if (name.isBlank()) {
				throw new IllegalArgumentException("name must not be blank");
			}
			arguments = arguments == null ? new JsonObject() : arguments.deepCopy();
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
