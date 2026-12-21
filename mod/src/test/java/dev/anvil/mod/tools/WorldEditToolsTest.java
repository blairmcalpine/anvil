package dev.anvil.mod.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldEditToolsTest {

	@Test
	void checkedBoxVolumeComputesExactAndRejectsOverflow() {
		assertEquals(24L, ToolSupport.checkedBoxVolume(0, 0, 0, 1, 2, 3, 100));
		assertEquals(24L, ToolSupport.checkedBoxVolume(1, 2, 3, 0, 0, 0, 100));
		assertThrows(
				IllegalArgumentException.class,
				() -> ToolSupport.checkedBoxVolume(0, 0, 0, 1_000_000, 1_000_000, 1_000_000, 32_768)
		);
		assertThrows(
				IllegalArgumentException.class,
				() -> ToolSupport.checkedBoxVolume(0, 0, 0, 10, 10, 10, 100)
		);
	}

	@Test
	void compilePaletteRegionRunLengthEncodesAlongX() {
		JsonObject args = new JsonObject();
		args.add("min", vec3(0, 64, 0));
		args.add("max", vec3(3, 64, 0));

		JsonArray palette = new JsonArray();
		palette.add("stone");
		palette.add("oak_planks");
		args.add("palette", palette);

		// [stone, stone, stone, oak_planks]
		JsonArray voxels = new JsonArray();
		voxels.add(0);
		voxels.add(0);
		voxels.add(0);
		voxels.add(1);
		args.add("voxels", voxels);

		List<String> commands = WorldEditTools.compilePaletteRegion(args);
		assertEquals(
				List.of(
						"fill 0 64 0 2 64 0 stone",
						"setblock 3 64 0 oak_planks"
				),
				commands
		);
	}

	@Test
	void compilePaletteRegionRejectsExcessiveCommandCount() {
		JsonObject args = new JsonObject();
		args.add("min", vec3(0, 64, 0));
		args.add("max", vec3(15, 64, 31)); // 512 alternating blocks -> 512 setblock commands > 256 cap

		JsonArray palette = new JsonArray();
		palette.add("stone");
		palette.add("dirt");
		args.add("palette", palette);

		JsonArray voxels = new JsonArray();
		for (int z = 0; z < 32; z++) {
			for (int x = 0; x < 16; x++) {
				voxels.add((x + z) & 1);
			}
		}
		args.add("voxels", voxels);

		assertThrows(IllegalArgumentException.class, () -> WorldEditTools.compilePaletteRegion(args));
	}

	@Test
	void validatesTargetSelectorsAndRejectsInjection() {
		assertTrue(WorldEditTools.isValidTarget("@s"));
		assertTrue(WorldEditTools.isValidTarget("@n"));
		assertTrue(WorldEditTools.isValidTarget("@a[distance=..5]"));
		assertTrue(WorldEditTools.isValidTarget("Steve_123"));

		assertFalse(WorldEditTools.isValidTarget("@a[tag=foo] diamond 64 [x=1]"));
		assertFalse(WorldEditTools.isValidTarget("@s\ngive @a diamond"));
	}

	@Test
	void validatesIdentifiersAndFormatsPlainCoordinates() {
		assertEquals("minecraft:cow", WorldEditTools.validateResourceLocation("minecraft:cow", "entityType"));
		assertThrows(
				IllegalArgumentException.class,
				() -> WorldEditTools.validateResourceLocation("cow[facing=north]", "entityType")
		);
		assertEquals("oak_stairs[facing=north]", WorldEditTools.validateBlockSpec("oak_stairs[facing=north]", "block"));

		assertEquals("10000000", WorldEditTools.formatPlainDouble(1.0E7));
		assertEquals("0.00001", WorldEditTools.formatPlainDouble(1.0E-5));
		assertEquals("64.5", WorldEditTools.formatPlainDouble(64.5));

		assertThrows(IllegalArgumentException.class, () -> ToolSupport.rejectNewlines("say hi\ngive @s tnt", "command"));
	}

	private static JsonArray vec3(int x, int y, int z) {
		JsonArray arr = new JsonArray();
		arr.add(x);
		arr.add(y);
		arr.add(z);
		return arr;
	}
}
