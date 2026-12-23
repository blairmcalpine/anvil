package dev.anvil.mod.builder;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java helper for classifying non-ground vegetation/cover blocks and summarizing
 * sampled column surface heights into grounding statistics.
 */
public final class GroundStats {

	private static final Set<String> NON_GROUND_EXACT = Set.of(
			"air",
			"cave_air",
			"void_air",
			"water",
			"lava",
			"short_grass",
			"tall_grass",
			"fern",
			"large_fern",
			"dead_bush",
			"snow",
			"poppy",
			"dandelion",
			"blue_orchid",
			"allium",
			"azure_bluet",
			"oxeye_daisy",
			"cornflower",
			"lily_of_the_valley",
			"sunflower",
			"lilac",
			"rose_bush",
			"peony",
			"vine",
			"glow_lichen",
			"moss_carpet",
			"pink_petals",
			"sugar_cane",
			"cactus",
			"seagrass",
			"tall_seagrass",
			"kelp",
			"kelp_plant",
			"lily_pad",
			"bush",
			"firefly_bush",
			"short_dry_grass",
			"tall_dry_grass",
			"wildflowers",
			"leaf_litter"
	);

	private GroundStats() {}

	/**
	 * Returns {@code true} if the block ID represents air, fluids, foliage, flowers, or
	 * thin surface cover that should be skipped when searching for solid ground.
	 */
	public static boolean isNonGroundBlock(String rawBlockId) {
		if (rawBlockId == null || rawBlockId.isEmpty()) {
			return true;
		}
		String id = BlockStateBuilder.stripProperties(rawBlockId).toLowerCase(Locale.ROOT);
		if (id.startsWith("minecraft:")) {
			id = id.substring("minecraft:".length());
		}
		return NON_GROUND_EXACT.contains(id)
				|| id.endsWith("_leaves")
				|| id.endsWith("_tulip")
				|| id.endsWith("_sapling")
				|| id.endsWith("_carpet");
	}

	/**
	 * Computes summary statistics from valid ground surface Y samples.
	 * Returns {@code null} if {@code samples} is empty.
	 */
	public static Summary compute(int[] samples) {
		if (samples == null || samples.length == 0) {
			return null;
		}
		int[] sorted = samples.clone();
		Arrays.sort(sorted);

		int minY = sorted[0];
		int maxY = sorted[sorted.length - 1];
		int medianY = sorted[(sorted.length - 1) / 2];

		Map<Integer, Integer> counts = new HashMap<>();
		int modeY = minY;
		int bestCount = 0;
		for (int y : sorted) {
			int count = counts.merge(y, 1, Integer::sum);
			// Sorted ascending, so strict '>' deterministically breaks ties toward the lowest Y.
			if (count > bestCount) {
				bestCount = count;
				modeY = y;
			}
		}

		int slope = maxY - minY;
		return new Summary(minY, maxY, medianY, modeY, slope, slope <= 0, sorted.length);
	}

	public record Summary(
			int minSurfaceY,
			int maxSurfaceY,
			int medianSurfaceY,
			int modeSurfaceY,
			int slope,
			boolean isFlat,
			int sampleCount
	) {}
}
