package dev.anvil.mod.ui;

import dev.anvil.core.provider.ModelInfo;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelListTest {

	private static final List<ModelInfo> CATALOG = List.of(
			new ModelInfo("claude-opus-5-6", "Claude Opus 5.6", 0, 0, null, null, null, null, 0),
			ModelInfo.unknown("gpt-5.4"),
			ModelInfo.unknown("gpt-5.4-mini"));

	@Test
	void recentModelsComeFirstThenTheCurrentOne() {
		assertEquals(List.of("gpt-5.4-mini", "typed-before", "gpt-5.4", "claude-opus-5-6"),
				ids(ModelList.rows(CATALOG, List.of("gpt-5.4-mini", "typed-before"), "gpt-5.4", "")));
	}

	@Test
	void searchMatchesEveryWordAndOffersTheTextAsAnId() {
		List<ModelList.Row> rows = ModelList.rows(CATALOG, List.of(), "", "opus claude");

		assertEquals(List.of("claude-opus-5-6", "opus claude"), ids(rows));
		assertTrue(rows.getLast().typed());
		assertEquals(List.of("gpt-5.4", "gpt-5.4-mini"), ids(ModelList.rows(CATALOG, List.of(), "", "gpt-5.4")));
		assertEquals(List.of("my-model"), ids(ModelList.rows(List.of(), List.of(), "", "my-model")));
	}

	@Test
	void scrollingKeepsTheHighlightOnScreen() {
		assertEquals(3, ModelList.scrollTo(0, 7, 5, 20));
		assertEquals(2, ModelList.scrollTo(8, 2, 5, 20));
		assertEquals(15, ModelList.clampOffset(99, 5, 20));
		assertEquals(0, ModelList.clampOffset(3, 5, 2));
	}

	private static List<String> ids(List<ModelList.Row> rows) {
		return rows.stream().map(ModelList.Row::id).toList();
	}
}
