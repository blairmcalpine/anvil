package dev.anvil.mod.builder;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuildQaTest {

	@Test
	void detectsFloatingRoofComponentAndSpanFraction() {
		String[] palette = {"air", "stone", "spruce_planks"};
		int[] voxels = new int[5 * 4 * 5];
		// Grounded stone pillar at (0, 0..1, 0)
		voxels[idx(0, 0, 0, 5, 5)] = 1;
		voxels[idx(0, 1, 0, 5, 5)] = 1;
		// Floating spruce plank strip at y=3 spanning full width x=0..4
		for (int x = 0; x < 5; x++) {
			voxels[idx(x, 3, 2, 5, 5)] = 2;
		}

		BuildQa.QaReport report = BuildQa.inspect(
				new BuildQa.QaRegion(0, 64, 0, 4, 67, 4, palette, voxels, null, null)
		);
		assertEquals(1, report.floatingComponents().size());
		BuildQa.FloatingComponent fc = report.floatingComponents().get(0);
		assertEquals(5, fc.blockCount());
		assertEquals(1.0, fc.maxSpanFraction());
		assertEquals(67, fc.minY());
	}

	@Test
	void detectsUnsupportedTorchesAndDarkInteriorFloors() {
		String[] palette = {"air", "stone", "torch", "lantern[hanging=false]"};
		int[] voxels = new int[3 * 4 * 3];
		byte[] blockLight = new byte[voxels.length];
		byte[] skyLight = new byte[voxels.length];
		// Floor at y=0
		voxels[idx(1, 0, 1, 3, 3)] = 1;
		// Floating torch at (0, 2, 0) with air below
		voxels[idx(0, 2, 0, 3, 3)] = 2;
		// Floating lantern at (2, 2, 2) with air below
		voxels[idx(2, 2, 2, 3, 3)] = 3;

		BuildQa.QaReport report = BuildQa.inspect(
				new BuildQa.QaRegion(0, 64, 0, 2, 67, 2, palette, voxels, blockLight, skyLight)
		);
		assertEquals(2, report.unsupportedBlocks().size());
		assertEquals(1, report.darkInteriorFloors().size());
		assertTrue(report.hasIssues());
	}

	@Test
	void globMatcherHandlesWildcardsAndNamespaces() {
		assertTrue(GlobMatcher.matchesAny("minecraft:oak_leaves", List.of("*_leaves")));
		assertTrue(GlobMatcher.matchesAny("water", List.of("lava", "water")));
		assertTrue(GlobMatcher.matchesAny("glass_pane", List.of("glass*")));
		assertFalse(GlobMatcher.matchesAny("stone_bricks", List.of("*_leaves", "water")));
	}

	private static int idx(int x, int y, int z, int sx, int sz) {
		return (y * sz + z) * sx + x;
	}
}
