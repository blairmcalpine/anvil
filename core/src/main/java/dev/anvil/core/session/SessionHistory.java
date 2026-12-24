package dev.anvil.core.session;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Questions about a conversation history that matter when saving and restoring it. */
public final class SessionHistory {

	/** Stands in for a result that had not arrived when the history was saved. */
	public static final String INTERRUPTED_RESULT =
			"Interrupted before a result was recorded. The action may or may not have happened; check before retrying.";

	private static final int MAX_TITLE_CHARS = 60;

	private SessionHistory() {}

	/**
	 * Returns a history that providers accept on resume. Every tool call without a result gets an error
	 * result (pi-style), which keeps the record that the call was made.
	 */
	public static List<Message> closeOpenToolCalls(List<Message> history) {
		List<Message> closed = new ArrayList<>(history.size());
		int i = 0;
		while (i < history.size()) {
			Message message = history.get(i++);
			closed.add(message);
			Map<String, ContentBlock.ToolCall> open = new LinkedHashMap<>();
			message.toolCalls().forEach(call -> open.put(call.id(), call));
			if (open.isEmpty()) {
				continue;
			}
			while (i < history.size() && history.get(i).role() == Role.TOOL) {
				for (ContentBlock block : history.get(i).blocks()) {
					if (block instanceof ContentBlock.ToolResult result) {
						open.remove(result.toolCallId());
					}
				}
				closed.add(history.get(i++));
			}
			for (ContentBlock.ToolCall call : open.values()) {
				ContentBlock result = new ContentBlock.ToolResult(call.id(), call.name(), INTERRUPTED_RESULT, true);
				closed.add(new Message(Role.TOOL, List.of(result), message.timestamp()));
			}
		}
		return List.copyOf(closed);
	}

	/** For files that predate the saved flag: only a plain reply at the end means the model had finished. */
	static boolean looksUnfinished(List<Message> history) {
		if (history.isEmpty()) {
			return false;
		}
		Message last = history.getLast();
		return last.role() != Role.ASSISTANT || !last.toolCalls().isEmpty();
	}

	/** Whether a message is the stand-in compaction leaves for older turns, not something the player typed. */
	public static boolean isCompactionSummary(Message message) {
		return message.role() == Role.USER && message.plainText().startsWith("[Compacted earlier conversation summary");
	}

	/** A one-line title from the first thing the player asked. */
	public static String title(List<Message> history) {
		return history.stream()
				.filter(m -> m.role() == Role.USER && !isCompactionSummary(m))
				.findFirst()
				.map(m -> title(m.plainText()))
				.orElse("");
	}

	public static String title(String prompt) {
		String flat = prompt.replaceAll("\\s+", " ").strip();
		return flat.codePointCount(0, flat.length()) <= MAX_TITLE_CHARS
				? flat
				: flat.substring(0, flat.offsetByCodePoints(0, MAX_TITLE_CHARS - 1)).stripTrailing() + "…";
	}
}
