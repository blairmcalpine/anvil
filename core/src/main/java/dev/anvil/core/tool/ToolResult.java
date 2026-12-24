package dev.anvil.core.tool;

import dev.anvil.core.message.ContentBlock;

import java.util.List;

/**
 * Structured output returned by a tool.
 * Includes deterministic truncation so large world scans never blow up the LLM context window,
 * and optional multimodal {@link ContentBlock.Image} attachments (e.g. renders).
 */
public record ToolResult(String text, boolean isError, boolean truncated, List<ContentBlock.Image> images) {

	public static final int DEFAULT_MAX_CHARS = 8_000;

	public ToolResult {
		text = text == null ? "" : text;
		images = images == null ? List.of() : List.copyOf(images);
	}

	public ToolResult(String text, boolean isError, boolean truncated) {
		this(text, isError, truncated, List.of());
	}

	public static ToolResult ok(String text) {
		return new ToolResult(text == null ? "" : text, false, false, List.of());
	}

	public static ToolResult okWithImages(String text, List<ContentBlock.Image> images) {
		return new ToolResult(text == null ? "" : text, false, false, images);
	}

	public static ToolResult error(String message) {
		return new ToolResult(
				message == null || message.isBlank() ? "Unknown error" : message,
				true,
				false,
				List.of()
		);
	}

	public ToolResult truncateTo(int maxChars) {
		return truncateTo(maxChars, OutputLimit.Keep.HEAD_TAIL, "");
	}

	/** Cuts to {@code maxChars} of the original text, adding a note that says how much is missing. */
	public ToolResult truncateTo(int maxChars, OutputLimit.Keep keep, String hint) {
		if (maxChars < 0) {
			throw new IllegalArgumentException("maxChars must not be negative: " + maxChars);
		}
		if (text.length() <= maxChars) {
			return this;
		}
		int omitted = text.length() - maxChars;
		String note = "[truncated: omitted " + omitted + " characters to fit context budget"
				+ (hint.isEmpty() ? "" : ". " + hint) + "]";
		String bounded = switch (keep) {
			case HEAD -> text.substring(0, maxChars) + "\n\n" + note;
			case TAIL -> note + "\n\n" + text.substring(text.length() - maxChars);
			case HEAD_TAIL -> text.substring(0, maxChars - maxChars / 2) + "\n\n" + note + "\n\n"
					+ text.substring(text.length() - maxChars / 2);
		};
		return new ToolResult(bounded, isError, true, images);
	}
}
