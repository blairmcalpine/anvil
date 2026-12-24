package dev.anvil.mod.ui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * Folds runs of finished read-only calls into one row, like opencode's activity summaries. Running and
 * failed calls are never folded, so nothing that needs attention is hidden.
 */
public final class TranscriptGrouping {

	/** Keeps a group's expanded flag apart from the flag of the entry whose id it borrows. */
	private static final long GROUP_KEY = 1L << 62;

	private TranscriptGrouping() {}

	/** One entry, or a group of at least two calls with any reasoning between them. */
	public record Block(List<TranscriptStore.Entry> entries) {

		public boolean isGroup() {
			return entries.size() > 1;
		}

		public TranscriptStore.EntryKind kind() {
			return entries.getFirst().kind();
		}

		/** Stable while later calls join the group, so it stays expanded. */
		public long key() {
			return isGroup() ? GROUP_KEY | entries.getFirst().id() : entries.getFirst().id();
		}
	}

	public static List<Block> group(List<TranscriptStore.Entry> entries) {
		List<Block> blocks = new ArrayList<>();
		int i = 0;
		while (i < entries.size()) {
			int end = i + 1;
			if (isFoldable(entries.get(i))) {
				for (int next = i + 1; next < entries.size(); next++) {
					TranscriptStore.Entry entry = entries.get(next);
					if (isFoldable(entry)) {
						end = next + 1;
					} else if (entry.kind() != TranscriptStore.EntryKind.REASONING || entry.isStillThinking()) {
						break;
					}
				}
			}
			blocks.add(new Block(entries.subList(i, end)));
			i = end;
		}
		return blocks;
	}

	/** For example {@code ▸ ✓ 3 lookups · get_block_at ×2, get_inventory · 1.2s}. */
	public static String header(Block group, boolean expanded) {
		Map<String, Integer> tools = new LinkedHashMap<>();
		int calls = 0;
		long durationMs = 0;
		int images = 0;
		for (TranscriptStore.Entry entry : group.entries()) {
			if (entry.tool() != null) {
				tools.merge(entry.text(), 1, Integer::sum);
				calls++;
				durationMs += entry.tool().durationMs();
				images += entry.images().size();
			}
		}
		StringJoiner names = new StringJoiner(", ");
		tools.forEach((name, count) -> names.add(count == 1 ? name : name + " ×" + count));
		return (expanded ? "▾ " : "▸ ") + "✓ " + calls + " lookups · " + names + " · "
				+ TranscriptLayout.formatDuration(durationMs) + (images == 0 ? "" : " · " + images + " img");
	}

	private static boolean isFoldable(TranscriptStore.Entry entry) {
		return entry.tool() != null
				&& entry.tool().status() == TranscriptStore.ToolStatus.OK
				&& ToolSummary.isReadOnly(entry.text());
	}
}
