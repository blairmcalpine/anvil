package dev.anvil.core.agent;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Keeps conversation history within a token budget (pi/opencode-style).
 * Uses a fast deterministic heuristic (~4 chars/token) so we don't depend on
 * provider-specific tokenizers in the core loop.
 */
public final class ContextManager {

	private ContextManager() {}

	public static int estimateTokens(String text) {
		if (text == null || text.isEmpty()) {
			return 0;
		}
		return (text.length() + 3) / 4;
	}

	public static int estimateTokens(Message message) {
		Objects.requireNonNull(message, "message must not be null");
		int total = 4; // per-message framing overhead
		for (ContentBlock block : message.blocks()) {
			total += switch (block) {
				case ContentBlock.Text t -> estimateTokens(t.text());
				case ContentBlock.Image img -> 1_000;
				case ContentBlock.ToolCall c -> estimateTokens(c.name()) + estimateTokens(c.arguments().toString());
				case ContentBlock.ToolResult r -> estimateTokens(r.toolName()) + estimateTokens(r.content());
			};
		}
		return total;
	}

	public static int estimateTokens(List<Message> messages) {
		Objects.requireNonNull(messages, "messages must not be null");
		int total = 0;
		for (Message msg : messages) {
			total += estimateTokens(msg);
		}
		return total;
	}

	/**
	 * Compacts older turns when estimated token usage exceeds {@code tokenBudget}.
	 * Preserves the most recent {@code keepRecent} messages verbatim while avoiding
	 * splitting between an assistant tool call and its trailing tool result messages.
	 */
	public static CompactionResult compactIfNeeded(List<Message> history, int tokenBudget, int keepRecent) {
		Objects.requireNonNull(history, "history must not be null");
		if (tokenBudget <= 0) {
			throw new IllegalArgumentException("tokenBudget must be positive: " + tokenBudget);
		}
		if (keepRecent < 0) {
			throw new IllegalArgumentException("keepRecent must not be negative: " + keepRecent);
		}

		List<Message> snapshot = List.copyOf(history);
		int beforeTokens = estimateTokens(snapshot);
		if (beforeTokens <= tokenBudget || snapshot.size() <= keepRecent) {
			return new CompactionResult(snapshot, false, beforeTokens);
		}

		int split = Math.max(0, snapshot.size() - keepRecent);
		// Avoid leaving orphaned TOOL result messages at the start of `recent`.
		while (split < snapshot.size() && snapshot.get(split).role() == Role.TOOL) {
			split++;
		}
		if (split == 0) {
			return new CompactionResult(snapshot, false, beforeTokens);
		}

		List<Message> older = snapshot.subList(0, split);
		List<Message> recent = snapshot.subList(split, snapshot.size());

		StringBuilder summary = new StringBuilder("[Compacted earlier conversation summary]\n");
		for (Message msg : older) {
			String snippet = summarizeOne(msg);
			if (!snippet.isEmpty()) {
				summary.append("- ").append(msg.role().name().toLowerCase(Locale.ROOT)).append(": ")
						.append(snippet).append('\n');
			}
		}

		List<Message> compacted = new ArrayList<>(1 + recent.size());
		compacted.add(Message.user(summary.toString().trim()));
		compacted.addAll(recent);
		return new CompactionResult(List.copyOf(compacted), true, beforeTokens);
	}

	private static String summarizeOne(Message msg) {
		StringBuilder sb = new StringBuilder();
		for (ContentBlock block : msg.blocks()) {
			switch (block) {
				case ContentBlock.Text t -> sb.append(clip(t.text(), 120)).append(' ');
				case ContentBlock.Image img -> sb.append("[image ").append(img.mimeType()).append("] ");
				case ContentBlock.ToolCall c -> sb.append("[called ").append(c.name()).append("] ");
				case ContentBlock.ToolResult r -> sb.append("[result ").append(r.toolName())
						.append(r.isError() ? " ERROR" : " ok").append("] ");
			}
		}
		return sb.toString().trim();
	}

	private static String clip(String text, int max) {
		String oneLine = text.replace('\n', ' ').trim();
		if (oneLine.length() <= max) {
			return oneLine;
		}
		return oneLine.substring(0, max) + "...";
	}

	public record CompactionResult(List<Message> messages, boolean compacted, int estimatedTokensBefore) {
		public CompactionResult {
			messages = List.copyOf(messages);
		}
	}
}
