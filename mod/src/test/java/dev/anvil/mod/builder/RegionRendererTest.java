package dev.anvil.mod.builder;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.List;

import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

	@Test
	void renderCameraViewProducesValidJpegAtRequestedSizeAndVariesByPosition() throws IOException {
		String[] palette = {"air", "stone", "oak_planks", "glass"};
		int[] voxels = new int[4 * 3 * 4];
		for (int z = 0; z < 4; z++) {
			for (int x = 0; x < 4; x++) {
				voxels[z * 4 + x] = 1;
				if (x == 0 || x == 3 || z == 0 || z == 3) {
					voxels[(1 * 4 + z) * 4 + x] = (x == 1 || x == 2) && z == 3 ? 3 : 2;
				}
				voxels[(2 * 4 + z) * 4 + x] = 2;
			}
		}
		RegionRenderer.RegionData data = new RegionRenderer.RegionData(0, 64, 0, 3, 66, 3, palette, voxels);

		RegionRenderer.CameraOptions front = new RegionRenderer.CameraOptions(
				2.0, 66.5, 10.0,
				2.0, 65.5, 2.0,
				55.0,
				640, 480,
				null,
				List.of(),
				List.of(new RegionRenderer.HighlightBox(1, 65, 3, 2, 65, 3))
		);
		RegionRenderer.CameraOptions side = new RegionRenderer.CameraOptions(
				10.0, 67.5, -4.0,
				2.0, 65.5, 2.0,
				55.0,
				640, 480,
				null,
				List.of(),
				List.of()
		);

		RegionRenderer.RenderedImage imgA = RegionRenderer.renderCameraView(data, front);
		RegionRenderer.RenderedImage imgB = RegionRenderer.renderCameraView(data, side);

		assertEquals(640, imgA.width());
		assertEquals(480, imgA.height());
		assertEquals(44, imgA.nonAirBlocks());

		byte[] jpeg = Base64.getDecoder().decode(imgA.base64());
		assertTrue(jpeg.length > 1_000);
		assertEquals((byte) 0xFF, jpeg[0]);
		assertEquals((byte) 0xD8, jpeg[1]);
		BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(jpeg));
		assertNotNull(decoded);
		assertEquals(640, decoded.getWidth());
		assertEquals(480, decoded.getHeight());

		assertNotEquals(imgA.base64(), imgB.base64());
	}
}
