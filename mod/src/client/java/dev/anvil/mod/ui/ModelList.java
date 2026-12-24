package dev.anvil.mod.ui;

import dev.anvil.core.provider.ModelInfo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Ordering, search, and scrolling for the model list, with no Minecraft dependencies. */
public final class ModelList {

	private ModelList() {}

	/**
	 * @param info the provider's entry, or {@code null} if the list does not have this ID
	 * @param typed the row that uses the search text as a model ID
	 */
	public record Row(String id, ModelInfo info, String label, boolean recent, boolean typed) {}

	/**
	 * Recently used models first, as in opencode, then the current one, then the provider's order. Every
	 * word of the search must appear in the ID or name. Text that is not itself an ID can be used as one.
	 */
	public static List<Row> rows(List<ModelInfo> catalog, List<String> recents, String current, String query) {
		Map<String, ModelInfo> byId = new LinkedHashMap<>();
		catalog.forEach(info -> byId.put(info.id(), info));
		Map<String, Row> rows = new LinkedHashMap<>();
		recents.forEach(id -> rows.put(id, row(id, byId.get(id), true)));
		if (!current.isEmpty()) {
			rows.putIfAbsent(current, row(current, byId.get(current), false));
		}
		byId.forEach((id, info) -> rows.putIfAbsent(id, row(id, info, false)));

		String search = query.strip();
		String[] words = search.toLowerCase(Locale.ROOT).split("\\s+");
		List<Row> matches = new ArrayList<>();
		for (Row row : rows.values()) {
			String text = (row.id() + " " + row.label()).toLowerCase(Locale.ROOT);
			boolean all = true;
			for (String word : words) {
				all &= text.contains(word);
			}
			if (all) {
				matches.add(row);
			}
		}
		if (!search.isEmpty() && matches.stream().noneMatch(row -> row.id().equalsIgnoreCase(search))) {
			matches.add(new Row(search, null, "Use \"" + search + "\" as the model ID", false, true));
		}
		return matches;
	}

	/** The first row to show so that {@code highlight} is on screen. */
	public static int scrollTo(int offset, int highlight, int visible, int size) {
		int next = offset;
		if (highlight < next) {
			next = highlight;
		} else if (highlight >= next + visible) {
			next = highlight - visible + 1;
		}
		return clampOffset(next, visible, size);
	}

	public static int clampOffset(int offset, int visible, int size) {
		return Math.clamp(offset, 0, Math.max(0, size - visible));
	}

	private static Row row(String id, ModelInfo info, boolean recent) {
		return new Row(id, info, info == null ? id : info.displayName(), recent, false);
	}
}
