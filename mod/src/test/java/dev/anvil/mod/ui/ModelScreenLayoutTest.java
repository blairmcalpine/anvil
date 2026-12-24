package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelScreenLayoutTest {

	/** Scaled sizes from the smallest Minecraft allows, through large GUI scales, to a big window. */
	private static final int[][] SIZES = {{320, 240}, {427, 240}, {480, 270}, {640, 360}, {854, 480}, {1920, 1080}};

	@Test
	void nothingOverlapsOrLeavesTheScreen() {
		for (int[] size : SIZES) {
			ModelScreenLayout layout = ModelScreenLayout.of(size[0], size[1]);
			List<ModelScreenLayout.Rect> all = List.of(
					layout.provider(), layout.baseUrl(), layout.apiKey(), layout.reveal(), layout.load(),
					layout.search(), layout.list(), layout.details(), layout.notice(), layout.effort(),
					layout.contextDown(), layout.context(), layout.contextUp(), layout.save(), layout.back());
			String where = size[0] + "x" + size[1];
			for (int i = 0; i < all.size(); i++) {
				ModelScreenLayout.Rect a = all.get(i);
				assertTrue(a.x() >= 0 && a.y() >= 0 && a.right() <= size[0] && a.bottom() <= size[1], where + " " + a);
				assertTrue(a.width() > 0 && a.height() > 0, where + " " + a);
				for (ModelScreenLayout.Rect b : all.subList(i + 1, all.size())) {
					boolean overlap = a.x() < b.right() && b.x() < a.right() && a.y() < b.bottom() && b.y() < a.bottom();
					assertFalse(overlap, where + " " + a + " " + b);
				}
			}
			assertTrue(layout.visibleRows() >= 5, where + " shows " + layout.visibleRows() + " rows");
			assertTrue(layout.context().width() >= 150, where);
		}
	}
}
