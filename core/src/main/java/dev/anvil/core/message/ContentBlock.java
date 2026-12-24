package dev.anvil.core.message;

import com.google.gson.JsonObject;

import java.util.Objects;

/**
 * Canonical content blocks used internally by the harness.
 * Provider adapters translate to/from their native wire formats so provider-specific
 * JSON never leaks into the agent loop, tools, or session logs.
 */
public sealed interface ContentBlock
		permits ContentBlock.Text, ContentBlock.Thinking, ContentBlock.Image, ContentBlock.ToolCall,
		ContentBlock.ToolResult {

	/** @param phase OpenAI's label for interim versus final text, which it wants back unchanged; may be empty */
	record Text(String text, String phase) implements ContentBlock {
		public Text {
			text = text == null ? "" : text;
			phase = phase == null ? "" : phase;
		}

		public Text(String text) {
			this(text, "");
		}
	}

	/**
	 * Reasoning the provider wants back unchanged (Anthropic and OpenAI).
	 *
	 * @param text readable summary; may be empty even when {@code signature} is not
	 * @param redactedData encrypted payload: a redacted Anthropic block, or an OpenAI reasoning item
	 * @param binding what the block is valid for, written and checked by the adapter that produced it.
	 *     Blocks from another provider never match, so they are left out after a switch.
	 */
	record Thinking(String text, String signature, String redactedData, String binding) implements ContentBlock {
		public Thinking {
			text = text == null ? "" : text;
			signature = signature == null ? "" : signature;
			redactedData = redactedData == null ? "" : redactedData;
			binding = binding == null ? "" : binding;
		}
	}

	/**
	 * Base64-encoded image attachment (e.g. a rendered view of a Minecraft region).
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

	/** @param argumentsError why the model's arguments could not be read; empty when they could */
	record ToolCall(String id, String name, JsonObject arguments, String thoughtSignature, String argumentsError)
			implements ContentBlock {
		public ToolCall {
			Objects.requireNonNull(id, "id must not be null");
			Objects.requireNonNull(name, "name must not be null");
			if (name.isBlank()) {
				throw new IllegalArgumentException("name must not be blank");
			}
			arguments = arguments == null ? new JsonObject() : arguments.deepCopy();
			thoughtSignature = thoughtSignature == null ? "" : thoughtSignature;
			argumentsError = argumentsError == null ? "" : argumentsError;
		}

		public ToolCall(String id, String name, JsonObject arguments, String thoughtSignature) {
			this(id, name, arguments, thoughtSignature, "");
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
