package dev.anvil.mod.ui;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.session.SessionHistory;
import dev.anvil.core.tool.ToolResult;

import java.util.ArrayList;
import java.util.List;

/** Rebuilds what the player saw from a saved history. */
public final class TranscriptRestore {

	private static final String OMITTED_IMAGE_PREFIX = "[Earlier image omitted";

	private TranscriptRestore() {}

	public static void restore(TranscriptStore transcript, List<Message> history) {
		// Calls wait here for their result, so each row is added where it finished, as it was live.
		List<ContentBlock.ToolCall> open = new ArrayList<>();
		for (Message message : history) {
			switch (message.role()) {
				case USER -> {
					if (SessionHistory.isCompactionSummary(message)) {
						transcript.add(TranscriptStore.EntryKind.SYSTEM,
								"Earlier conversation was summarized to save context.");
					} else {
						transcript.add(TranscriptStore.EntryKind.USER, SessionHistory.playerText(message));
					}
				}
				case ASSISTANT -> {
					for (ContentBlock block : message.blocks()) {
						switch (block) {
							case ContentBlock.Thinking thinking -> transcript.addPastReasoning(thinking.text());
							case ContentBlock.Text text -> transcript.add(TranscriptStore.EntryKind.ASSISTANT, text.text());
							case ContentBlock.ToolCall call -> open.add(call);
							default -> {
							}
						}
					}
				}
				case TOOL -> addResult(transcript, open, message);
				default -> {
				}
			}
		}
		transcript.endAssistantStream();
	}

	private static void addResult(TranscriptStore transcript, List<ContentBlock.ToolCall> open, Message message) {
		ContentBlock.ToolResult result = null;
		List<ContentBlock.Image> images = new ArrayList<>();
		boolean imageOmitted = false;
		for (ContentBlock block : message.blocks()) {
			switch (block) {
				case ContentBlock.ToolResult r -> result = r;
				case ContentBlock.Image image -> images.add(image);
				case ContentBlock.Text text -> imageOmitted |= text.text().startsWith(OMITTED_IMAGE_PREFIX);
				default -> {
				}
			}
		}
		if (result == null) {
			return;
		}
		for (int i = 0; i < open.size(); i++) {
			if (open.get(i).id().equals(result.toolCallId())) {
				transcript.startTool(result.toolCallId(), result.toolName(), open.remove(i).arguments());
				break;
			}
		}
		// First, so a long result cannot push the note past the display limit.
		String content = imageOmitted ? "[image not kept]\n" + result.content() : result.content();
		transcript.finishTool(result.toolCallId(), result.toolName(),
				new ToolResult(content, result.isError(), false, images), TranscriptStore.UNTIMED);
	}
}
