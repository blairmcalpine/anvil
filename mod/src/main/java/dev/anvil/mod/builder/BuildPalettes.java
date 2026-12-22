package dev.anvil.mod.builder;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Curated architectural block palettes so the LLM produces cohesive, high-contrast builds
 * instead of defaulting to flat single-material boxes.
 */
public final class BuildPalettes {

	private static final List<Palette> PALETTES = List.of(
			new Palette(
					"spruce_cottage",
					"cobblestone",
					"spruce_planks",
					"stripped_spruce_log",
					"spruce_log",
					"dark_oak_stairs",
					"dark_oak_slab",
					"spruce_trapdoor",
					"glass_pane",
					"spruce_door",
					"lantern",
					"Mix cobblestone and mossy_cobblestone in the foundation plinth; overhang dark oak gable roof by 1 block."
			),
			new Palette(
					"stone_watchtower",
					"deepslate_bricks",
					"stone_bricks",
					"cracked_stone_bricks",
					"cobblestone",
					"deepslate_brick_stairs",
					"deepslate_brick_slab",
					"stone_brick_wall",
					"iron_bars",
					"spruce_door",
					"lantern",
					"Keep walls tall and narrow with crenellated wall/slab battlements and recessed arrow-slit windows."
			),
			new Palette(
					"oak_farmhouse",
					"stone_bricks",
					"white_terracotta",
					"oak_planks",
					"oak_log",
					"spruce_stairs",
					"spruce_slab",
					"oak_fence",
					"glass_pane",
					"oak_door",
					"lantern",
					"Contrast light terracotta upper walls against dark oak log framing and a stone foundation."
			),
			new Palette(
					"cherry_shrine",
					"polished_andesite",
					"cherry_planks",
					"stripped_cherry_log",
					"cherry_log",
					"deepslate_tile_stairs",
					"deepslate_tile_slab",
					"cherry_fence",
					"pink_stained_glass_pane",
					"cherry_door",
					"lantern",
					"Use a wide dark deepslate roof with upturned corner accents and warm lanterns."
			),
			new Palette(
					"modern_quartz",
					"gray_concrete",
					"smooth_quartz",
					"light_gray_concrete",
					"gray_concrete",
					"smooth_quartz_stairs",
					"smooth_quartz_slab",
					"oak_trapdoor",
					"light_blue_stained_glass_pane",
					"dark_oak_door",
					"sea_lantern",
					"Emphasize clean horizontal overhangs, asymmetric massing, and large floor-to-ceiling glass panes."
			),
			new Palette(
					"desert_villa",
					"smooth_sandstone",
					"sandstone",
					"cut_sandstone",
					"stripped_oak_log",
					"cut_sandstone_stairs",
					"smooth_sandstone_slab",
					"sandstone_wall",
					"white_stained_glass_pane",
					"acacia_door",
					"lantern",
					"Pair stepped flat/parapet terraces with recessed shade arches and warm wood accents."
			)
	);

	private BuildPalettes() {}

	public static List<Palette> all() {
		return PALETTES;
	}

	public static Optional<Palette> find(String style) {
		if (style == null || style.isBlank()) {
			return Optional.empty();
		}
		String needle = style.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
		Optional<Palette> exact = PALETTES.stream().filter(p -> p.style().equals(needle)).findFirst();
		if (exact.isPresent()) {
			return exact;
		}
		return PALETTES.stream().filter(p -> p.style().contains(needle)).findFirst();
	}

	public record Palette(
			String style,
			String foundation,
			String wallPrimary,
			String wallAccent,
			String pillar,
			String roofStair,
			String roofRidge,
			String trim,
			String window,
			String door,
			String lighting,
			String notes
	) {}
}
