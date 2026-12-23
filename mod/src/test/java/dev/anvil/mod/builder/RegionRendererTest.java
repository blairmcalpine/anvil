package dev.anvil.mod.builder;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegionRendererTest {

	@Test
	void rendersValidContactSheetJpegAndRespectsCutY() throws IOException {
		String[] palette = {"air", "stone", "spruce_planks", "spruce_stairs[facing=north,half=bottom]"};
		int[] voxels = new int[4 * 3 * 4];
		// Fill floor y=0 with stone, walls y=1 with spruce_planks, roof y=2 with stairs.
		for (int z = 0; z < 4; z++) {
			for (int x = 0; x < 4; x++) {
				voxels[z * 4 + x] = 1;
				if (x == 0 || x == 3 || z == 0 || z == 3) {
					voxels[(1 * 4 + z) * 4 + x] = 2;
				}
				voxels[(2 * 4 + z) * 4 + x] = 3;
			}
		}

		RegionRenderer.RegionData data = new RegionRenderer.RegionData(0, 64, 0, 3, 66, 3, palette, voxels);
		RegionRenderer.RenderedSheet full = RegionRenderer.renderContactSheet(data, (Integer) null);
		assertEquals(960, full.width());
		assertEquals(720, full.height());
		assertEquals(44, full.nonAirBlocks());
		byte[] jpeg = Base64.getDecoder().decode(full.base64());
		assertTrue(jpeg.length > 1_000);
		// JPEG SOI marker: FF D8
		assertEquals((byte) 0xFF, jpeg[0]);
		assertEquals((byte) 0xD8, jpeg[1]);

		RegionRenderer.RenderedSheet cut = RegionRenderer.renderContactSheet(data, 65);
		assertEquals(2, cut.sizeY());
		assertEquals(28, cut.nonAirBlocks());
	}

	@Test
	void rendersDistinctSilhouettesForDifferentStairFacings() throws IOException {
		RegionRenderer.RenderedSheet north = RegionRenderer.renderContactSheet(
				new RegionRenderer.RegionData(0, 64, 0, 0, 64, 0, new String[]{"oak_stairs[facing=north,half=bottom]"}, new int[]{0}),
				(Integer) null
		);
		RegionRenderer.RenderedSheet south = RegionRenderer.renderContactSheet(
				new RegionRenderer.RegionData(0, 64, 0, 0, 64, 0, new String[]{"oak_stairs[facing=south,half=bottom]"}, new int[]{0}),
				(Integer) null
		);
		assertNotEquals(north.base64(), south.base64());
	}
}
