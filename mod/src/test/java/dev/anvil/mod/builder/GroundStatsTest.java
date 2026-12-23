package dev.anvil.mod.builder;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GroundStatsTest {

	@Test
	void computesStatsForFlatTerrain() {
		GroundStats.Summary s = GroundStats.compute(new int[]{64, 64, 64, 64});
		assertEquals(64, s.minSurfaceY());
		assertEquals(64, s.maxSurfaceY());
		assertEquals(64, s.medianSurfaceY());
		assertEquals(64, s.modeSurfaceY());
		assertEquals(0, s.slope());
		assertTrue(s.isFlat());
		assertEquals(4, s.sampleCount());
	}

	@Test
	void computesStatsForSlopedTerrain() {
		GroundStats.Summary s = GroundStats.compute(new int[]{68, 64, 65, 65, 65, 67, 64});
		assertEquals(64, s.minSurfaceY());
		assertEquals(68, s.maxSurfaceY());
		assertEquals(65, s.medianSurfaceY());
		assertEquals(65, s.modeSurfaceY());
		assertEquals(4, s.slope());
		assertFalse(s.isFlat());
		assertEquals(7, s.sampleCount());
	}

	@Test
	void breaksModeTieTowardLowestYAndHandlesEmptyInput() {
		GroundStats.Summary tie = GroundStats.compute(new int[]{70, 62, 70, 62});
		assertEquals(62, tie.modeSurfaceY());
		assertEquals(62, tie.medianSurfaceY());
		assertEquals(8, tie.slope());
		assertFalse(tie.isFlat());

		assertNull(GroundStats.compute(new int[]{}));
		assertNull(GroundStats.compute(null));
	}

	@Test
	void classifiesNonGroundBlocks() {
		assertTrue(GroundStats.isNonGroundBlock("air"));
		assertTrue(GroundStats.isNonGroundBlock("minecraft:oak_leaves"));
		assertTrue(GroundStats.isNonGroundBlock("water[level=0]"));
		assertTrue(GroundStats.isNonGroundBlock("short_grass"));
		assertTrue(GroundStats.isNonGroundBlock("poppy"));
		assertTrue(GroundStats.isNonGroundBlock("snow[layers=1]"));
		assertTrue(GroundStats.isNonGroundBlock("pink_tulip"));

		assertFalse(GroundStats.isNonGroundBlock("grass_block"));
		assertFalse(GroundStats.isNonGroundBlock("stone"));
		assertFalse(GroundStats.isNonGroundBlock("dirt"));
		assertFalse(GroundStats.isNonGroundBlock("snow_block"));
	}
}
