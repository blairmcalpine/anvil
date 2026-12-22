package dev.anvil.mod.builder;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuilderEngineTest {

	@Test
	void gableRoofOrientsStairsTowardRidgeAndCapsOddSpan() {
		StructureCompiler.CompiledBuild build = StructureCompiler.compileGableRoof(
				0, 70, 0,
				5, 5, // odd span -> 3 layers with overhang 0
				0,
				"spruce_stairs",
				"spruce_planks",
				"spruce_slab",
				"x"
		);

		List<String> flat = build.commandGroups().stream().flatMap(List::stream).toList();
		// Layer 0: north slope faces south, south slope faces north.
		assertTrue(flat.contains("fill 0 70 0 4 70 0 spruce_stairs[facing=south,half=bottom,shape=straight]"));
		assertTrue(flat.contains("fill 0 70 4 4 70 4 spruce_stairs[facing=north,half=bottom,shape=straight]"));
		// Odd-span apex capped with spruce_slab.
		assertTrue(flat.contains("fill 0 72 2 4 72 2 spruce_slab"));
	}

	@Test
	void gableRoofEvenSpanFacesApexOutward() {
		StructureCompiler.CompiledBuild build = StructureCompiler.compileGableRoof(
				0, 70, 0,
				6, 4,
				0,
				"oak_stairs",
				"",
				"",
				"x"
		);
		List<String> flat = build.commandGroups().stream().flatMap(List::stream).toList();
		assertTrue(flat.contains("fill 0 71 1 5 71 1 oak_stairs[facing=north,half=top,shape=straight]"));
		assertTrue(flat.contains("fill 0 71 2 5 71 2 oak_stairs[facing=south,half=top,shape=straight]"));
	}

	@Test
	void boxRoomEmitsPairedDoorInSingleAtomicGroup() {
		StructureCompiler.CompiledBuild room = StructureCompiler.compileBoxRoom(
				10, 64, 20,
				5, 5, 3,
				"spruce_planks",
				"oak_planks",
				"oak_log",
				"oak_door",
				Facing.SOUTH,
				"glass_pane"
		);
		assertTrue(room.commandGroups().stream().anyMatch(group ->
				group.size() == 2
						&& group.get(0).contains("oak_door[facing=north,half=lower")
						&& group.get(1).contains("oak_door[facing=north,half=upper")
		));
	}

	@Test
	void blueprintRotatesCoordsAndBlockStatesAndPairsDoors() {
		List<List<String>> layers = List.of(
				List.of(
						" S ",
						" D "
				)
		);
		Map<Character, String> legend = Map.of(
				'S', "oak_stairs[facing=south,half=bottom,shape=straight]",
				'D', "oak_door"
		);
		// Rotate from SOUTH to WEST (1 quarter turn clockwise).
		StructureCompiler.CompiledBuild build = StructureCompiler.compileBlueprint(0, 64, 0, layers, legend, Facing.WEST);
		List<String> flat = build.commandGroups().stream().flatMap(List::stream).toList();

		assertTrue(flat.stream().anyMatch(c -> c.contains("oak_stairs[facing=west,half=bottom,shape=straight]")));
		assertTrue(build.commandGroups().stream().anyMatch(g ->
				g.size() == 2
						&& g.get(0).contains("oak_door[facing=west,half=lower")
						&& g.get(1).contains("oak_door[facing=west,half=upper")
		));
	}

	@Test
	void rotatesStatesAndValidatesFacing() {
		assertEquals("oak_log[axis=z]", BlockStateBuilder.rotateStateCw("oak_log[axis=x]", 1));
		assertEquals(
				"oak_stairs[facing=east,half=bottom,shape=straight]",
				BlockStateBuilder.rotateStateCw("oak_stairs[facing=north,half=bottom,shape=straight]", 1)
		);
		assertEquals(Facing.EAST, Facing.parse("e"));
	}
}
