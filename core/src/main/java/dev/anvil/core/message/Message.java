package dev.anvil.core.message;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Immutable canonical conversation message.
 */
public record Message(Role role, List<ContentBlock> blocks, Instant timestamp) {

	public Message {
		Objects.requireNonNull(role, "role must not be null");
		Objects.requireNonNull(blocks, "blocks must not be null");
		blocks = List.copyOf(blocks);
		timestamp = timestamp == null ? Instant.now() : timestamp;
	}

	public static Message user(String text) {
		return new Message(Role.USER, List.of(new ContentBlock.Text(text)), Instant.now());
	}

	public static Message assistantText(String text) {
		return new Message(Role.ASSISTANT, List.of(new ContentBlock.Text(text)), Instant.now());
	}

	public static Message assistant(List<ContentBlock> blocks) {
		return new Message(Role.ASSISTANT, blocks, Instant.now());
	}

	public static Message toolResult(String toolCallId, String toolName, String content, boolean isError) {
		return toolResult(toolCallId, toolName, content, isError, List.of());
	}

	public static Message toolResult(
			String toolCallId,
			String toolName,
			String content,
			boolean isError,
			List<ContentBlock.Image> images
	) {
		List<ContentBlock> blocks = new java.util.ArrayList<>();
		blocks.add(new ContentBlock.ToolResult(toolCallId, toolName, content, isError));
		if (images != null) {
			blocks.addAll(images);
		}
		return new Message(Role.TOOL, blocks, Instant.now());
	}

	public String plainText() {
		StringBuilder sb = new StringBuilder();
		for (ContentBlock block : blocks) {
			if (block instanceof ContentBlock.Text text) {
				if (!sb.isEmpty()) {
					sb.append('\n');
				}
				sb.append(text.text());
			}
		}
		return sb.toString();
	}

	public List<ContentBlock.ToolCall> toolCalls() {
		return blocks.stream()
				.filter(ContentBlock.ToolCall.class::isInstance)
				.map(ContentBlock.ToolCall.class::cast)
				.toList();
	}
}
