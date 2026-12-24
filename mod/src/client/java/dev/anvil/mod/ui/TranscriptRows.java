package dev.anvil.mod.ui;

import dev.anvil.core.message.ContentBlock;

import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Turns transcript entries into the fixed-height rows that {@link AnvilScreen} draws and clicks. */
final class TranscriptRows {

	private static final int MAX_IMAGE_WIDTH = 260;
	private static final int MAX_IMAGE_HEIGHT = 195;
	private static final int IMAGE_PADDING_Y = 4;
	private static final int IMAGE_INDENT = 18;
	private static final int DETAIL_INDENT = 18;
	private static final int GROUP_INDENT = 10;
	private static final int NO_ENTRY = -1;
	private static final int COLOR_ASSISTANT = 0xFFE2E8F0;
	private static final int COLOR_TOOL_ARGS = 0xFF64748B;
	private static final int COLOR_TOOL_DETAIL = 0xFFCBD5E1;
	private static final int COLOR_TOOL = 0xFF94A3B8;
	private static final int COLOR_MUTED = 0xFF9AA5B4;
	private static final int COLOR_ERROR = 0xFFF87171;
	private static final int COLOR_LINK = 0xFF60A5FA;
	private static final int COLOR_SYSTEM = 0xFFC4B5FD;

	private TranscriptRows() {}

	static List<RenderRow> build(
			Font font,
			List<TranscriptStore.Entry> entries,
			Set<Long> expanded,
			int contentLeft,
			int maxWidth,
			RowAction resumeAction
	) {
		List<RenderRow> result = new ArrayList<>();
		int safeWidth = Math.max(40, maxWidth);
		int detailWidth = Math.max(40, safeWidth - DETAIL_INDENT);
		int maxImgWidth = Math.min(MAX_IMAGE_WIDTH, Math.max(40, safeWidth - IMAGE_INDENT - 8));

		TranscriptStore.EntryKind previous = null;
		for (TranscriptGrouping.Block block : TranscriptGrouping.group(entries)) {
			TranscriptStore.Entry entry = block.entries().getFirst();
			int gap = TranscriptLayout.gapBetween(previous, entry.kind());
			previous = entry.kind();
			if (gap > 0) {
				result.add(new GapRow(gap));
			}
			if (block.isGroup()) {
				appendGroupRows(result, font, block, expanded, safeWidth, maxImgWidth);
				continue;
			}
			if (entry.kind() == TranscriptStore.EntryKind.USER) {
				result.add(bubbleRow(font, entry, contentLeft, safeWidth));
				continue;
			}
			if (entry.kind() == TranscriptStore.EntryKind.REASONING) {
				appendReasoningRows(result, font, entry, expanded.contains(entry.id()), 0, detailWidth);
				continue;
			}
			if (entry.kind() == TranscriptStore.EntryKind.TOOL) {
				appendToolRows(result, font, entry, expanded.contains(entry.id()), 0, safeWidth, maxImgWidth);
				continue;
			}
			if (entry.kind() == TranscriptStore.EntryKind.ERROR) {
				appendErrorRows(result, font, entry, expanded.contains(entry.id()), safeWidth, detailWidth);
				continue;
			}

			String prefix = entry.kind() == TranscriptStore.EntryKind.SYSTEM ? "• " : "";
			int color = entry.kind() == TranscriptStore.EntryKind.SYSTEM ? COLOR_SYSTEM : COLOR_ASSISTANT;

			// A streamed reply can open with blank lines, which would stack on top of the entry gap.
			String body = entry.kind() == TranscriptStore.EntryKind.ASSISTANT
					? MarkdownFormatter.toMinecraft(entry.text().stripLeading())
					: entry.text();
			for (FormattedCharSequence seq : font.split(Component.literal(prefix + body), safeWidth)) {
				result.add(new TextRow(entry.id(), RowAction.NONE, seq, color, 0));
			}
			appendImageRows(result, font, entry, maxImgWidth);
		}
		if (resumeAction == RowAction.RESUME && !entries.isEmpty()) {
			boolean afterError = entries.getLast().kind() == TranscriptStore.EntryKind.ERROR;
			String link = afterError ? "↻ Try again" : "▶ Continue";
			result.add(new GapRow(TranscriptLayout.LINK_GAP));
			result.add(new TextRow(
					NO_ENTRY, RowAction.RESUME, Component.literal(link).getVisualOrderText(), COLOR_LINK, 0));
		}
		return result;
	}

	/** One row for a run of lookups, which opens into the usual row for each. */
	private static void appendGroupRows(
			List<RenderRow> out,
			Font font,
			TranscriptGrouping.Block group,
			Set<Long> expanded,
			int width,
			int maxImgWidth
	) {
		boolean open = expanded.contains(group.key());
		String header = ScreenText.clip(font, TranscriptGrouping.header(group, open), width);
		out.add(new TextRow(group.key(), RowAction.TOGGLE, visual(header), COLOR_TOOL, 0));
		if (!open) {
			return;
		}
		for (TranscriptStore.Entry entry : group.entries()) {
			boolean entryOpen = expanded.contains(entry.id());
			if (entry.kind() == TranscriptStore.EntryKind.REASONING) {
				appendReasoningRows(out, font, entry, entryOpen, GROUP_INDENT, Math.max(40, width - DETAIL_INDENT));
			} else {
				appendToolRows(out, font, entry, entryOpen, GROUP_INDENT, width, maxImgWidth);
			}
		}
	}

	/** The last few lines while the model is reasoning, then a "Thought for Ns" row that expands. */
	private static void appendReasoningRows(
			List<RenderRow> out,
			Font font,
			TranscriptStore.Entry entry,
			boolean expanded,
			int indent,
			int detailWidth
	) {
		String text = TranscriptLayout.reasoningText(entry.detail());
		if (entry.isStillThinking()) {
			List<FormattedCharSequence> lines = font.split(Component.literal(text), detailWidth);
			int from = Math.max(0, lines.size() - TranscriptLayout.LIVE_REASONING_LINES);
			for (FormattedCharSequence seq : lines.subList(from, lines.size())) {
				out.add(new TextRow(entry.id(), RowAction.NONE, seq, COLOR_TOOL_ARGS, DETAIL_INDENT));
			}
			return;
		}
		String header = TranscriptLayout.thoughtHeader(entry, expanded);
		RowAction action = text.isEmpty() ? RowAction.NONE : RowAction.TOGGLE;
		out.add(new TextRow(entry.id(), action, visual(header), COLOR_MUTED, indent));
		if (expanded && !text.isEmpty()) {
			appendDetailRows(out, font, entry.id(), text, COLOR_TOOL_ARGS, detailWidth);
		}
	}

	/** A tinted card: the plain-language message, then a toggle for the technical detail when there is one. */
	private static void appendErrorRows(
			List<RenderRow> out,
			Font font,
			TranscriptStore.Entry entry,
			boolean expanded,
			int width,
			int detailWidth
	) {
		int textWidth = Math.max(40, width - 4);
		for (FormattedCharSequence seq : font.split(Component.literal("✕ " + entry.text()), textWidth)) {
			out.add(new TextRow(entry.id(), RowAction.NONE, seq, COLOR_ERROR, 2, true));
		}
		if (entry.detail().isEmpty()) {
			return;
		}
		String toggle = expanded ? "▾ Hide details" : "▸ Details";
		out.add(new TextRow(
				entry.id(), RowAction.TOGGLE, Component.literal(toggle).getVisualOrderText(), COLOR_MUTED, 2, true));
		if (expanded) {
			for (String rawLine : entry.detail().split("\\R", -1)) {
				String line = rawLine.isEmpty() ? " " : rawLine;
				for (FormattedCharSequence seq : font.split(Component.literal(line), detailWidth)) {
					out.add(new TextRow(entry.id(), RowAction.NONE, seq, COLOR_TOOL_ARGS, DETAIL_INDENT, true));
				}
			}
		}
	}

	private static BubbleRow bubbleRow(Font font, TranscriptStore.Entry entry, int contentLeft, int contentWidth) {
		List<FormattedCharSequence> lines =
				font.split(Component.literal(entry.text()), TranscriptLayout.bubbleWrapWidth(contentWidth));
		int longest = 0;
		for (FormattedCharSequence line : lines) {
			longest = Math.max(longest, font.width(line));
		}
		return new BubbleRow(
				entry.id(), lines, TranscriptLayout.userBubble(contentLeft, contentWidth, longest, lines.size()));
	}

	private static void appendToolRows(
			List<RenderRow> out,
			Font font,
			TranscriptStore.Entry entry,
			boolean expanded,
			int indent,
			int width,
			int maxImgWidth
	) {
		String header = ScreenText.clip(font, TranscriptLayout.toolHeader(entry, expanded), width - indent);
		int color = entry.tool().status() == TranscriptStore.ToolStatus.ERROR ? COLOR_ERROR : COLOR_TOOL;
		out.add(new TextRow(entry.id(), RowAction.TOGGLE, visual(header), color, indent));
		if (!expanded) {
			return;
		}

		int detailWidth = Math.max(40, width - DETAIL_INDENT);
		if (!entry.tool().args().isEmpty()) {
			appendDetailRows(out, font, entry.id(), "Arguments", COLOR_MUTED, detailWidth);
			appendDetailRows(out, font, entry.id(), entry.tool().args(), COLOR_TOOL_ARGS, detailWidth);
		}
		if (!entry.detail().isEmpty()) {
			appendDetailRows(out, font, entry.id(), "Result", COLOR_MUTED, detailWidth);
			appendDetailRows(out, font, entry.id(), entry.detail(), COLOR_TOOL_DETAIL, detailWidth);
		} else if (entry.images().isEmpty()) {
			boolean running = entry.tool().status() == TranscriptStore.ToolStatus.RUNNING;
			String placeholder = running ? "(waiting for result)" : "(no output)";
			appendDetailRows(out, font, entry.id(), placeholder, COLOR_MUTED, detailWidth);
		}
		appendImageRows(out, font, entry, maxImgWidth);
	}

	private static FormattedCharSequence visual(String text) {
		return Component.literal(text).getVisualOrderText();
	}

	private static void appendDetailRows(
			List<RenderRow> out,
			Font font,
			long entryId,
			String text,
			int color,
			int maxWidth
	) {
		for (String rawLine : text.split("\\R", -1)) {
			String line = rawLine.isEmpty() ? " " : rawLine;
			for (FormattedCharSequence seq : font.split(Component.literal(line), maxWidth)) {
				out.add(new TextRow(entryId, RowAction.NONE, seq, color, DETAIL_INDENT));
			}
		}
	}

	private static void appendImageRows(
			List<RenderRow> out,
			Font font,
			TranscriptStore.Entry entry,
			int maxImgWidth
	) {
		List<ContentBlock.Image> images = entry.images();
		for (int i = 0; i < images.size(); i++) {
			TranscriptImageCache.CachedTexture texture = TranscriptImageCache.getOrCreate(entry.id(), i, images.get(i));
			if (texture == null) {
				out.add(new TextRow(
						entry.id(),
						RowAction.NONE,
						Component.literal("[image unavailable]").getVisualOrderText(),
						COLOR_MUTED,
						DETAIL_INDENT
				));
				continue;
			}
			double scaleW = (double) maxImgWidth / texture.width();
			double scaleH = (double) MAX_IMAGE_HEIGHT / texture.height();
			double scale = Math.min(1.0, Math.min(scaleW, scaleH));
			int drawW = Math.max(1, (int) Math.round(texture.width() * scale));
			int drawH = Math.max(1, (int) Math.round(texture.height() * scale));
			out.add(new ImageRow(entry.id(), texture, drawW, drawH));
		}
	}

	sealed interface RenderRow permits TextRow, BubbleRow, ImageRow, GapRow {
		long entryId();

		int height();
	}

	/** What clicking a row does. */
	enum RowAction {
		NONE,
		/** Expand or collapse the row's entry. */
		TOGGLE,
		/** Continue the stopped or failed run. */
		RESUME
	}

	/** @param card whether the row sits on an error card's tinted background */
	record TextRow(
			long entryId, RowAction action, FormattedCharSequence text, int color, int indent, boolean card)
			implements RenderRow {
		TextRow(long entryId, RowAction action, FormattedCharSequence text, int color, int indent) {
			this(entryId, action, text, color, indent, false);
		}

		@Override
		public int height() {
			return TranscriptLayout.LINE_HEIGHT;
		}
	}

	record BubbleRow(long entryId, List<FormattedCharSequence> lines, TranscriptLayout.Bubble bubble)
			implements RenderRow {
		@Override
		public int height() {
			return bubble.height();
		}
	}

	/** Spacing between entries. It belongs to no entry, so scroll-on-toggle lands on the header itself. */
	record GapRow(int height) implements RenderRow {
		@Override
		public long entryId() {
			return NO_ENTRY;
		}
	}

	record ImageRow(long entryId, TranscriptImageCache.CachedTexture texture, int drawWidth, int drawHeight)
			implements RenderRow {
		@Override
		public int height() {
			return drawHeight + IMAGE_PADDING_Y;
		}
	}
}
