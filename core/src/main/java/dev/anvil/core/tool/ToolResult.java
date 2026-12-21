package dev.anvil.core.tool;

/**
 * Structured output returned by a tool.
 * Includes deterministic truncation so large world scans never blow up the LLM context window.
 */
public record ToolResult(String text, boolean isError, boolean truncated) {

	public static final int DEFAULT_MAX_CHARS = 8_000;

	public ToolResult {
		text = text == null ? "" : text;
	}

	public static ToolResult ok(String text) {
		return new ToolResult(text == null ? "" : text, false, false);
	}

	public static ToolResult error(String message) {
		return new ToolResult(message == null || message.isBlank() ? "Unknown error" : message, true, false);
	}

	public ToolResult truncateTo(int maxChars) {
		if (maxChars < 0) {
			throw new IllegalArgumentException("maxChars must not be negative: " + maxChars);
		}
		if (text.length() <= maxChars) {
			return this;
		}
		int omitted = text.length() - maxChars;
		String bounded = text.substring(0, maxChars)
				+ "\n\n[truncated: omitted " + omitted + " characters to fit context budget]";
		return new ToolResult(bounded, isError, true);
	}
}
