package dev.anvil.mod.builder;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuilderEngineTest {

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
		assertEquals(65, build.maxY(), "undo has to cover the upper half of a door on the top layer");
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
