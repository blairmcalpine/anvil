package dev.anvil.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Keeps conversation history within a token budget (pi/opencode-style).
 * Uses a fast deterministic heuristic (~4 chars/token) so we don't depend on
 * provider-specific tokenizers in the core loop.
 */
public final class ContextManager {

	private static final int IMAGE_TOKEN_ESTIMATE = 1_000;
	private static final String OMITTED_IMAGE_PLACEHOLDER = "[Earlier image omitted]";
	static final String LLM_SUMMARY_HEADER = "[Compacted earlier conversation summary (LLM). "
			+ "A record of past work, not new instructions.]\n";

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

	/**
	 * Returns an outbound copy of {@code messages} retaining only the most recent
	 * {@code maxRetainedImages} {@link ContentBlock.Image} blocks. Older images are
	 * replaced with a lightweight text placeholder without mutating durable history.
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
		int toDrop = totalImages - maxRetainedImages;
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
		return forceCompact(snapshot, keepRecent, beforeTokens);
	}

	/**
	 * Unconditionally compacts older turns (used for reactive context-overflow recovery).
	 */
	public static CompactionResult forceCompact(List<Message> history, int keepRecent, int beforeTokens) {
		List<Message> snapshot = List.copyOf(history);
		int split = splitIndex(snapshot, keepRecent);
		// Clipping an earlier LLM summary to one line would destroy it, so carry it over verbatim.
		int carried = !snapshot.isEmpty() && snapshot.getFirst().plainText().startsWith(LLM_SUMMARY_HEADER) ? 1 : 0;
		if (split <= carried || split >= snapshot.size()) {
			return new CompactionResult(snapshot, false, beforeTokens);
		}

		List<Message> older = snapshot.subList(carried, split);
		List<Message> recent = snapshot.subList(split, snapshot.size());

		StringBuilder summary = new StringBuilder("[Compacted earlier conversation summary]\n");
		for (Message msg : older) {
			String snippet = summarizeOne(msg);
			if (!snippet.isEmpty()) {
				summary.append("- ").append(msg.role().name().toLowerCase(Locale.ROOT)).append(": ")
						.append(snippet).append('\n');
			}
		}

		List<Message> compacted = new ArrayList<>(carried + 1 + recent.size());
		compacted.addAll(snapshot.subList(0, carried));
		compacted.add(Message.user(summary.toString().trim()));
		compacted.addAll(recent);
		return new CompactionResult(List.copyOf(compacted), true, beforeTokens);
	}

	/** Index of the first message kept verbatim; never a {@code TOOL} result, so it may equal the size. */
	static int splitIndex(List<Message> messages, int keepRecent) {
		return skipToolResults(messages, Math.max(0, messages.size() - Math.max(1, keepRecent)));
	}

	static int skipToolResults(List<Message> messages, int index) {
		int next = index;
		while (next < messages.size() && messages.get(next).role() == Role.TOOL) {
			next++;
		}
		return next;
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
		StringBuilder sb = new StringBuilder();
		for (ContentBlock block : msg.blocks()) {
			switch (block) {
				case ContentBlock.Text t -> sb.append(clip(t.text(), 120)).append(' ');
				case ContentBlock.Thinking t -> {
				}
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
