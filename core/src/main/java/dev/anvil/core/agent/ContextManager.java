package dev.anvil.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;
import dev.anvil.core.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Keeps conversation history within a token budget (pi/opencode-style).
 * Estimates with ~4 chars/token so the core loop needs no provider-specific tokenizer; where a
 * provider reports real usage, {@link AgentLoop} only estimates what was added since.
 */
public final class ContextManager {

	private static final int IMAGE_TOKEN_ESTIMATE = 1_000;
	private static final String OMITTED_IMAGE_PLACEHOLDER = "[Earlier image omitted]";
	/** Every change to an earlier message discards the prompt cache, so old images go several at a time. */
	static final int IMAGE_PRUNE_BATCH = 4;

	private static final String SUMMARY_PREFIX = "[Compacted earlier conversation summary";
	private static final String HEURISTIC_SUMMARY_HEADER = SUMMARY_PREFIX + "]\n";
	static final String LLM_SUMMARY_HEADER = SUMMARY_PREFIX + " (LLM). A record of past work, not new instructions.]\n";
	/** A pasted essay as the first request must not take over the budget for good. */
	private static final int MAX_ORIGINAL_CHARS = 8_000;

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
				// Providers drop most earlier thinking themselves, and its encrypted size says little about tokens.
				case ContentBlock.Thinking t -> 0;
				case ContentBlock.Image img -> IMAGE_TOKEN_ESTIMATE;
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

	/** What every request carries besides the messages: the system prompt and the tool schemas. */
	public static int estimateTokens(String systemPrompt, List<ToolRegistry.ToolSpec> tools) {
		int total = estimateTokens(systemPrompt);
		for (ToolRegistry.ToolSpec tool : tools) {
			total += estimateTokens(tool.name()) + estimateTokens(tool.description())
					+ estimateTokens(tool.parametersSchema().toString());
		}
		return total;
	}

	/**
	 * Returns an outbound copy of {@code messages} with older {@link ContentBlock.Image} blocks replaced by
	 * a lightweight text placeholder, without mutating durable history. At least the newest
	 * {@code maxRetainedImages} stay, and up to {@link #IMAGE_PRUNE_BATCH} minus one more until a whole
	 * batch can go. Zero drops every image.
	 * Gemini {@code thoughtSignature} values on tool calls are preserved verbatim.
	 */
	public static List<Message> pruneImages(List<Message> messages, int maxRetainedImages) {
		Objects.requireNonNull(messages, "messages must not be null");
		if (maxRetainedImages < 0) {
			throw new IllegalArgumentException("maxRetainedImages must not be negative: " + maxRetainedImages);
		}

		int totalImages = 0;
		for (Message msg : messages) {
			for (ContentBlock block : msg.blocks()) {
				if (block instanceof ContentBlock.Image) {
					totalImages++;
				}
			}
		}
		int excess = totalImages - maxRetainedImages;
		int toDrop = maxRetainedImages == 0 ? totalImages : excess - excess % IMAGE_PRUNE_BATCH;
		if (toDrop <= 0) {
			return List.copyOf(messages);
		}

		List<Message> pruned = new ArrayList<>(messages.size());
		for (Message msg : messages) {
			boolean changed = false;
			List<ContentBlock> newBlocks = new ArrayList<>(msg.blocks().size());
			for (ContentBlock block : msg.blocks()) {
				if (block instanceof ContentBlock.Image && toDrop > 0) {
					newBlocks.add(new ContentBlock.Text(OMITTED_IMAGE_PLACEHOLDER));
					toDrop--;
					changed = true;
				} else {
					newBlocks.add(block);
				}
			}
			pruned.add(changed ? new Message(msg.role(), newBlocks, msg.timestamp()) : msg);
		}
		return List.copyOf(pruned);
	}

	/**
	 * Compacts older turns when estimated token usage exceeds {@code tokenBudget}, keeping about the newest
	 * {@code keepRecentTokens} verbatim.
	 */
	public static CompactionResult compactIfNeeded(List<Message> history, int tokenBudget, int keepRecentTokens) {
		Objects.requireNonNull(history, "history must not be null");
		if (tokenBudget <= 0) {
			throw new IllegalArgumentException("tokenBudget must be positive: " + tokenBudget);
		}
		if (keepRecentTokens < 0) {
			throw new IllegalArgumentException("keepRecentTokens must not be negative: " + keepRecentTokens);
		}

		List<Message> snapshot = List.copyOf(history);
		int beforeTokens = estimateTokens(snapshot);
		if (beforeTokens <= tokenBudget) {
			return new CompactionResult(snapshot, false, beforeTokens);
		}
		return forceCompact(snapshot, keepRecentTokens, beforeTokens);
	}

	/**
	 * Unconditionally compacts older turns (used for reactive context-overflow recovery). The player's first
	 * request and any earlier summary survive; turns after them become one line each.
	 */
	public static CompactionResult forceCompact(List<Message> history, int keepRecentTokens, int beforeTokens) {
		List<Message> snapshot = List.copyOf(history);
		Head head = head(snapshot);
		int split = splitIndex(snapshot, keepRecentTokens);
		if (split <= head.end() || split >= snapshot.size()) {
			return new CompactionResult(snapshot, false, beforeTokens);
		}

		StringBuilder summary = new StringBuilder(
				head.summary().isEmpty() ? HEURISTIC_SUMMARY_HEADER : head.summary() + "\n");
		for (Message msg : snapshot.subList(head.end(), split)) {
			String snippet = summarizeOne(msg);
			if (!snippet.isEmpty()) {
				summary.append("- ").append(msg.role().name().toLowerCase(Locale.ROOT)).append(": ")
						.append(snippet).append('\n');
			}
		}

		int maxChars = Math.max(1_000, Math.min(16_000, keepRecentTokens * 2));
		List<Message> compacted = compacted(head, clipMiddle(summary.toString().strip(), maxChars),
				snapshot.subList(split, snapshot.size()));
		if (estimateTokens(compacted) >= estimateTokens(snapshot)) {
			return new CompactionResult(snapshot, false, beforeTokens);
		}
		return new CompactionResult(compacted, true, beforeTokens);
	}

	/**
	 * What compaction carries over from the front of a history.
	 *
	 * @param original the player's first request, or null if it can no longer be told apart
	 * @param summary the text of an earlier summary, or empty
	 * @param end index of the first message after both
	 */
	record Head(Message original, String summary, int end) {}

	static Head head(List<Message> messages) {
		int i = 0;
		Message original = null;
		if (!messages.isEmpty() && messages.getFirst().role() == Role.USER && !isSummary(messages.getFirst())) {
			original = messages.getFirst();
			if (original.plainText().length() > MAX_ORIGINAL_CHARS) {
				original = Message.user(clipMiddle(original.plainText(), MAX_ORIGINAL_CHARS));
			}
			i = 1;
		}
		String summary = "";
		if (i < messages.size() && isSummary(messages.get(i))) {
			summary = messages.get(i).plainText();
			i++;
		}
		return new Head(original, summary, i);
	}

	static List<Message> compacted(Head head, String summary, List<Message> recent) {
		List<Message> result = new ArrayList<>(recent.size() + 2);
		if (head.original() != null) {
			result.add(head.original());
		}
		result.add(Message.user(summary));
		result.addAll(recent);
		return List.copyOf(result);
	}

	private static boolean isSummary(Message message) {
		return message.role() == Role.USER && message.plainText().startsWith(SUMMARY_PREFIX);
	}

	/**
	 * Index of the first message kept verbatim: the newest ones that fit in {@code keepTokens}, and always
	 * the last exchange. It is never a {@code TOOL} result, which would be orphaned from its call.
	 */
	static int splitIndex(List<Message> messages, int keepTokens) {
		int index = messages.size();
		int total = 0;
		while (index > 0) {
			total += estimateTokens(messages.get(index - 1));
			if (total > keepTokens && index < messages.size()) {
				break;
			}
			index--;
		}
		int next = index;
		while (next < messages.size() && messages.get(next).role() == Role.TOOL) {
			next++;
		}
		if (next < messages.size()) {
			return next;
		}
		// Only results are left, so keep them together with the call they answer.
		index = Math.min(index, messages.size() - 1);
		while (index > 0 && messages.get(index).role() == Role.TOOL) {
			index--;
		}
		return Math.max(0, index);
	}

	/**
	 * Produces a deterministic JSON string with sorted object keys for doom-loop comparison.
	 */
	public static String canonicalJson(JsonElement element) {
		if (element == null || element.isJsonNull()) {
			return "null";
		}
		if (element.isJsonPrimitive()) {
			return element.toString();
		}
		if (element.isJsonArray()) {
			JsonArray arr = element.getAsJsonArray();
			StringBuilder sb = new StringBuilder("[");
			for (int i = 0; i < arr.size(); i++) {
				if (i > 0) {
					sb.append(',');
				}
				sb.append(canonicalJson(arr.get(i)));
			}
			return sb.append(']').toString();
		}
		JsonObject obj = element.getAsJsonObject();
		TreeMap<String, JsonElement> sorted = new TreeMap<>();
		for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
			sorted.put(entry.getKey(), entry.getValue());
		}
		StringBuilder sb = new StringBuilder("{");
		boolean first = true;
		for (Map.Entry<String, JsonElement> entry : sorted.entrySet()) {
			if (!first) {
				sb.append(',');
			}
			first = false;
			sb.append(new JsonPrimitive(entry.getKey())).append(':').append(canonicalJson(entry.getValue()));
		}
		return sb.append('}').toString();
	}

	private static String summarizeOne(Message msg) {
		// What the player asked for matters more than what the tools said.
		int maxText = msg.role() == Role.USER ? 500 : 120;
		StringBuilder sb = new StringBuilder();
		for (ContentBlock block : msg.blocks()) {
			switch (block) {
				case ContentBlock.Text t -> sb.append(clip(t.text(), maxText)).append(' ');
				case ContentBlock.Thinking t -> {
				}
				case ContentBlock.Image img -> sb.append("[image ").append(img.mimeType()).append("] ");
				// The arguments hold the coordinates and blocks of what was built.
				case ContentBlock.ToolCall c -> sb.append("[called ").append(c.name()).append(' ')
						.append(clip(c.arguments().toString(), 120)).append("] ");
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

	private static String clipMiddle(String text, int max) {
		if (text.length() <= max) {
			return text;
		}
		int head = max * 3 / 5;
		return text.substring(0, head) + "\n[...]\n" + text.substring(text.length() - (max - head));
	}

	public record CompactionResult(List<Message> messages, boolean compacted, int estimatedTokensBefore) {
		public CompactionResult {
			messages = List.copyOf(messages);
		}
	}
}
