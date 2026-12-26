package dev.anvil.mod.ui;

import dev.anvil.core.message.ContentBlock;

import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Turns transcript entries into the fixed-height rows that {@link AnvilScreen} draws and clicks. Wrapped
 * rows are cached between frames, so a screen must use a new instance when its font or size changes.
 */
final class TranscriptRows {

	private static final int MAX_IMAGE_WIDTH = 260;
	private static final int MAX_IMAGE_HEIGHT = 195;
	private static final int IMAGE_PADDING_Y = 4;
	private static final int IMAGE_INDENT = 18;
	private static final int DETAIL_INDENT = 18;
	private static final int GROUP_INDENT = 10;
	private static final int CHIP_HEIGHT = TranscriptLayout.LINE_HEIGHT + 9;
	private static final int NO_ENTRY = -1;
	private static final int COLOR_HEADING = 0xFFFFFFFF;
	private static final int COLOR_ASSISTANT = 0xFFE2E8F0;
	private static final int COLOR_TOOL_ARGS = 0xFF64748B;
	private static final int COLOR_TOOL_DETAIL = 0xFFCBD5E1;
	private static final int COLOR_TOOL = 0xFF94A3B8;
	private static final int COLOR_MUTED = 0xFF9AA5B4;
	private static final int COLOR_ERROR = 0xFFF87171;
	private static final int COLOR_LINK = 0xFF60A5FA;
	private static final int COLOR_SYSTEM = 0xFFC4B5FD;

	/** Everything a block's rows depend on. */
	private record State(List<TranscriptStore.Entry> entries, List<Boolean> open, int contentLeft, int width) {}

	private final RowCache<List<RenderRow>> cache = new RowCache<>();

	List<RenderRow> build(
			Font font,
			List<TranscriptStore.Entry> entries,
			Set<Long> expanded,
			int contentLeft,
			int maxWidth,
			RowAction resumeAction,
			TranscriptStore.Activity activity,
			long nowMs
	) {
		List<RenderRow> result = new ArrayList<>();
		int width = Math.max(40, maxWidth);

		TranscriptStore.EntryKind previous = null;
		for (TranscriptGrouping.Block block : TranscriptGrouping.group(entries)) {
			int gap = TranscriptLayout.gapBetween(previous, block.kind());
			previous = block.kind();
			if (gap > 0) {
				result.add(new GapRow(gap));
			}
			List<Boolean> open = new ArrayList<>();
			open.add(expanded.contains(block.key()));
			block.entries().forEach(entry -> open.add(expanded.contains(entry.id())));
			State state = new State(List.copyOf(block.entries()), open, contentLeft, width);
			for (RenderRow row : cache.get(block.key(), state, () -> wrap(font, block, expanded, contentLeft, width))) {
				result.add(switch (row) {
					case ImageSlot slot -> image(font, slot);
					case LiveThoughtSlot slot -> liveThought(slot, activity, nowMs);
					default -> row;
				});
			}
		}
		cache.endFrame();

		if (resumeAction == RowAction.RESUME && !entries.isEmpty()) {
			boolean afterError = entries.getLast().kind() == TranscriptStore.EntryKind.ERROR;
			String link = afterError ? "↻ Try again" : "▶ Continue";
			result.add(new GapRow(TranscriptLayout.LINK_GAP));
			result.add(new TextRow(NO_ENTRY, RowAction.RESUME, visual(link), COLOR_LINK, 0));
		}
		return result;
	}

	/** The empty state. With {@code missingKey} it asks for setup instead of offering examples. */
	static List<RenderRow> welcome(Font font, int maxWidth, boolean missingKey) {
		List<RenderRow> rows = new ArrayList<>();
		String heading = missingKey ? "Add an API key to get started" : "What should we build?";
		String intro = missingKey
				? "Anvil needs a key for your model provider. It stays in your config folder."
				: "Anvil looks around, places blocks and runs commands while you keep playing.";
		rows.add(new GapRow(8));
		rows.add(new TextRow(NO_ENTRY, RowAction.NONE, visual(heading), COLOR_HEADING, 0));
		for (FormattedCharSequence line : font.split(Component.literal(intro), maxWidth)) {
			rows.add(new TextRow(NO_ENTRY, RowAction.NONE, line, COLOR_MUTED, 0));
		}
		rows.add(new GapRow(6));
		if (missingKey) {
			rows.add(chip(font, NO_ENTRY, RowAction.SETTINGS, "Choose a model and add a key", maxWidth));
		} else {
			for (int i = 0; i < Welcome.EXAMPLES.size(); i++) {
				rows.add(chip(font, i, RowAction.EXAMPLE, Welcome.EXAMPLES.get(i), maxWidth));
			}
		}
		return rows;
	}

	private static ChipRow chip(Font font, long id, RowAction action, String label, int maxWidth) {
		String clipped = ScreenText.clip(font, label, maxWidth - 14);
		return new ChipRow(id, action, visual(clipped), font.width(clipped) + 14);
	}

	private static List<RenderRow> wrap(
			Font font, TranscriptGrouping.Block block, Set<Long> expanded, int contentLeft, int width) {
		List<RenderRow> rows = new ArrayList<>();
		if (block.isGroup()) {
			appendGroupRows(rows, font, block, expanded, width);
			return rows;
		}
		TranscriptStore.Entry entry = block.entries().getFirst();
		boolean open = expanded.contains(entry.id());
		switch (entry.kind()) {
			case USER -> rows.add(bubbleRow(font, entry, contentLeft, width));
			case REASONING -> appendReasoningRows(rows, font, entry, open, 0, width - DETAIL_INDENT);
			case TOOL -> appendToolRows(rows, font, entry, open, 0, width);
			case ERROR -> appendErrorRows(rows, font, entry, open, width);
			case ASSISTANT -> {
				// A streamed reply can open with blank lines, which would stack on top of the entry gap.
				String body = MarkdownFormatter.toMinecraft(entry.text().stripLeading());
				int textWidth = Math.max(40, width - CopyChip.GUTTER);
				for (FormattedCharSequence line : font.split(LegacyText.styled(body), textWidth)) {
					rows.add(new TextRow(entry.id(), RowAction.NONE, line, COLOR_ASSISTANT, 0));
				}
				appendImageRows(rows, entry, width);
			}
			case SYSTEM -> {
				for (FormattedCharSequence line : font.split(Component.literal("• " + entry.text()), width)) {
					rows.add(new TextRow(entry.id(), RowAction.NONE, line, COLOR_SYSTEM, 0));
				}
			}
		}
		return rows;
	}

	/** One row for a run of lookups, which opens into the usual row for each. */
	private static void appendGroupRows(
			List<RenderRow> out, Font font, TranscriptGrouping.Block group, Set<Long> expanded, int width) {
		boolean open = expanded.contains(group.key());
		String header = ScreenText.clip(font, TranscriptGrouping.header(group, open), width);
		out.add(new TextRow(group.key(), RowAction.TOGGLE, visual(header), COLOR_TOOL, 0));
		if (!open) {
			return;
		}
		for (TranscriptStore.Entry entry : group.entries()) {
			boolean entryOpen = expanded.contains(entry.id());
			if (entry.kind() == TranscriptStore.EntryKind.REASONING) {
				appendReasoningRows(out, font, entry, entryOpen, GROUP_INDENT, width - DETAIL_INDENT);
			} else {
				appendToolRows(out, font, entry, entryOpen, GROUP_INDENT, width);
			}
		}
	}

	/** A "Thinking" row while the model is reasoning, then "Thought for Ns". Both expand to the text. */
	private static void appendReasoningRows(
			List<RenderRow> out,
			Font font,
			TranscriptStore.Entry entry,
			boolean expanded,
			int indent,
			int detailWidth
	) {
		String text = TranscriptLayout.reasoningText(entry.detail());
		int textWidth = Math.max(40, detailWidth);
		if (entry.isStillThinking()) {
			out.add(new LiveThoughtSlot(entry, expanded, indent));
		} else {
			String header = TranscriptLayout.thoughtHeader(entry, expanded);
			RowAction action = text.isEmpty() ? RowAction.NONE : RowAction.TOGGLE;
			out.add(new TextRow(entry.id(), action, visual(header), COLOR_MUTED, indent));
		}
		if (expanded && !text.isEmpty()) {
			appendDetailRows(out, font, entry.id(), text, COLOR_TOOL_ARGS, textWidth);
		}
	}

	/** A tinted card: the plain-language message, then a toggle for the technical detail when there is one. */
	private static void appendErrorRows(
			List<RenderRow> out, Font font, TranscriptStore.Entry entry, boolean expanded, int width) {
		int textWidth = Math.max(40, width - CopyChip.GUTTER);
		for (FormattedCharSequence line : font.split(Component.literal("✕ " + entry.text()), textWidth)) {
			out.add(new TextRow(entry.id(), RowAction.NONE, line, COLOR_ERROR, 2, true));
		}
		if (entry.detail().isEmpty()) {
			return;
		}
		String toggle = expanded ? "▾ Hide details" : "▸ Details";
		out.add(new TextRow(entry.id(), RowAction.TOGGLE, visual(toggle), COLOR_MUTED, 2, true));
		if (expanded) {
			for (String rawLine : entry.detail().split("\\R", -1)) {
				String text = rawLine.isEmpty() ? " " : rawLine;
				for (FormattedCharSequence line : font.split(
						Component.literal(text), Math.max(40, width - DETAIL_INDENT))) {
					out.add(new TextRow(entry.id(), RowAction.NONE, line, COLOR_TOOL_ARGS, DETAIL_INDENT, true));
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
			List<RenderRow> out, Font font, TranscriptStore.Entry entry, boolean expanded, int indent, int width) {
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
		appendImageRows(out, entry, width);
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

	/** Textures can be evicted at any time, so the cache only remembers where each image goes. */
	private static void appendImageRows(List<RenderRow> out, TranscriptStore.Entry entry, int width) {
		int maxWidth = Math.min(MAX_IMAGE_WIDTH, Math.max(40, width - IMAGE_INDENT - 8));
		for (int i = 0; i < entry.images().size(); i++) {
			out.add(new ImageSlot(entry.id(), i, entry.images().get(i), maxWidth));
		}
	}

	private static RenderRow image(Font font, ImageSlot slot) {
		TranscriptImageCache.CachedTexture texture =
				TranscriptImageCache.getOrCreate(slot.entryId(), slot.index(), slot.image());
		if (texture == null) {
			return new TextRow(
					slot.entryId(), RowAction.NONE, visual("[image unavailable]"), COLOR_MUTED, DETAIL_INDENT);
		}
		double scaleW = (double) slot.maxWidth() / texture.width();
		double scaleH = (double) MAX_IMAGE_HEIGHT / texture.height();
		double scale = Math.min(1.0, Math.min(scaleW, scaleH));
		int drawW = Math.max(1, (int) Math.round(texture.width() * scale));
		int drawH = Math.max(1, (int) Math.round(texture.height() * scale));
		return new ImageRow(slot.entryId(), texture, drawW, drawH);
	}

	private static RenderRow liveThought(LiveThoughtSlot slot, TranscriptStore.Activity activity, long nowMs) {
		String header = TranscriptLayout.liveThoughtHeader(slot.entry(), slot.expanded(), activity, nowMs);
		return new TextRow(slot.entryId(), RowAction.TOGGLE, visual(header), COLOR_MUTED, slot.indent());
	}

	sealed interface RenderRow
			permits TextRow, BubbleRow, ChipRow, LiveThoughtSlot, ImageSlot, ImageRow, GapRow {
		long entryId();

		int height();
	}

	/** What clicking a row does. */
	enum RowAction {
		NONE,
		/** Expand or collapse the row's entry. */
		TOGGLE,
		/** Continue the stopped or failed run. */
		RESUME,
		/** Put the example numbered by the row's id in the prompt box. */
		EXAMPLE,
		SETTINGS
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

	/** A boxed, clickable label. */
	record ChipRow(long entryId, RowAction action, FormattedCharSequence text, int width) implements RenderRow {
		@Override
		public int height() {
			return CHIP_HEIGHT;
		}
	}

	/** Spacing between entries. It belongs to no entry, so scroll-on-toggle lands on the header itself. */
	record GapRow(int height) implements RenderRow {
		@Override
		public long entryId() {
			return NO_ENTRY;
		}
	}

	/** The header of live reasoning, whose spinner and timer move every frame. {@link #build} replaces every one. */
	record LiveThoughtSlot(TranscriptStore.Entry entry, boolean expanded, int indent) implements RenderRow {
		@Override
		public long entryId() {
			return entry.id();
		}

		@Override
		public int height() {
			return 0;
		}
	}

	/** An image not yet turned into a texture. {@link #build} replaces every one. */
	record ImageSlot(long entryId, int index, ContentBlock.Image image, int maxWidth) implements RenderRow {
		@Override
		public int height() {
			return 0;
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
