package dev.anvil.mod.builder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure-Java deterministic geometry compilers that translate high-level building intents
 * into atomic Minecraft command groups (eliminating backwards stairs and split doors).
 */
public final class StructureCompiler {

	public static final int MAX_COMPILED_COMMANDS = 32_768;
	private static final int MAX_SPAN = 512;
	private static final int MAX_HEIGHT = 384;

	private StructureCompiler() {}

	/**
	 * Compiles a compact layer-by-layer blueprint (each layer is rows of characters, bottom to top;
	 * row 0 = north, col 0 = west). Rotates coordinates and block states clockwise to match
	 * {@code facing} (default authored front is {@link Facing#SOUTH}).
	 */
	public static CompiledBuild compileBlueprint(
			int originX,
			int originY,
			int originZ,
			List<List<String>> layers,
			Map<Character, String> legend,
			Facing facing
	) {
		Objects.requireNonNull(layers, "layers must not be null");
		Objects.requireNonNull(legend, "legend must not be null");
		if (layers.isEmpty()) {
			throw new IllegalArgumentException("Blueprint must contain at least one layer.");
		}

		Facing targetFacing = facing == null ? Facing.SOUTH : facing;
		int quarterTurns = Math.floorMod(targetFacing.ordinal() - Facing.SOUTH.ordinal(), 4);

		int rawDepth = 0;
		int rawWidth = 0;
		for (List<String> layer : layers) {
			rawDepth = Math.max(rawDepth, layer.size());
			for (String row : layer) {
				rawWidth = Math.max(rawWidth, row.length());
			}
		}
		if (rawWidth == 0 || rawDepth == 0) {
			throw new IllegalArgumentException("Blueprint layers must not be empty.");
		}
		validateSpan(rawWidth, "blueprint width", 1, MAX_SPAN);
		validateSpan(rawDepth, "blueprint depth", 1, MAX_SPAN);
		validateSpan(layers.size(), "blueprint height", 1, MAX_HEIGHT);

		int rotWidth = (quarterTurns % 2 == 1) ? rawDepth : rawWidth;
		int rotDepth = (quarterTurns % 2 == 1) ? rawWidth : rawDepth;
		List<List<String>> groups = new ArrayList<>();
		java.util.Set<String> prevDoorUppers = new java.util.HashSet<>();

		for (int dy = 0; dy < layers.size(); dy++) {
			List<String> rows = layers.get(dy);
			String[][] grid = new String[rotDepth][rotWidth];
			java.util.Set<String> nextDoorUppers = new java.util.HashSet<>();
			for (int rz = 0; rz < rows.size(); rz++) {
				String row = rows.get(rz);
				for (int rx = 0; rx < row.length(); rx++) {
					char ch = row.charAt(rx);
					if (ch == ' ') {
						continue;
					}
					String spec = legend.get(ch);
					if (spec == null) {
						throw new IllegalArgumentException("Unknown blueprint legend character: '" + ch + "'");
					}
					int[] rot = rotateCoordCw(rx, rz, rawWidth, rawDepth, quarterTurns);
					if (prevDoorUppers.contains(rot[0] + "," + rot[1])) {
						// Preserve the upper half of a door placed on the layer directly below.
						continue;
					}
					grid[rot[1]][rot[0]] = BlockStateBuilder.rotateStateCw(spec, quarterTurns);
				}
			}

			int y = originY + dy;
			for (int z = 0; z < rotDepth; z++) {
				int x = 0;
				while (x < rotWidth) {
					String block = grid[z][x];
					if (block == null) {
						x++;
						continue;
					}
					if (BlockStateBuilder.isDoor(block)) {
						Facing doorFacing = BlockStateBuilder.extractFacing(block, targetFacing);
						groups.add(BlockStateBuilder.doorPair(block, originX + x, y, originZ + z, doorFacing));
						nextDoorUppers.add(x + "," + z);
						x++;
						continue;
					}
					int runStart = x;
					while (x + 1 < rotWidth && block.equals(grid[z][x + 1])) {
						x++;
					}
					if (runStart == x) {
						addSingle(groups, "setblock " + (originX + x) + " " + y + " " + (originZ + z) + " " + block);
					} else {
						addSingle(
								groups,
								fillCmd(originX + runStart, y, originZ + z, originX + x, y, originZ + z, block)
						);
					}
					x++;
				}
			}
			prevDoorUppers = nextDoorUppers;
		}

		checkCommandCap(groups);
		// A door on the top layer reaches one block above it, which undo has to know about.
		int doorTop = prevDoorUppers.isEmpty() ? 0 : 1;
		return new CompiledBuild(
				originX,
				originY,
				originZ,
				originX + rotWidth - 1,
				originY + layers.size() - 1 + doorTop,
				originZ + rotDepth - 1,
				groups
		);
	}

	private static int[] rotateCoordCw(int x, int z, int w, int d, int quarterTurns) {
		return switch (Math.floorMod(quarterTurns, 4)) {
			case 1 -> new int[]{d - 1 - z, x};
			case 2 -> new int[]{w - 1 - x, d - 1 - z};
			case 3 -> new int[]{z, w - 1 - x};
			default -> new int[]{x, z};
		};
	}

	private static void addSingle(List<List<String>> groups, String command) {
		groups.add(List.of(command));
	}

	private static String fillCmd(int x1, int y1, int z1, int x2, int y2, int z2, String block) {
		return "fill " + x1 + " " + y1 + " " + z1 + " " + x2 + " " + y2 + " " + z2 + " " + block;
	}

	private static void validateSpan(int value, String label, int min, int max) {
		if (value < min || value > max) {
			throw new IllegalArgumentException(label + " must be between " + min + " and " + max + ", got " + value);
		}
	}

	private static void checkCommandCap(List<List<String>> groups) {
		int total = 0;
		for (List<String> g : groups) {
			total += g.size();
		}
		if (total > MAX_COMPILED_COMMANDS) {
			throw new IllegalArgumentException(
					"Build compiles to " + total + " commands (max " + MAX_COMPILED_COMMANDS + "). Split it into smaller parts."
			);
		}
	}

	public record CompiledBuild(
			int minX,
			int minY,
			int minZ,
			int maxX,
			int maxY,
			int maxZ,
			List<List<String>> commandGroups
	) {
		public int totalCommands() {
			int total = 0;
			for (List<String> g : commandGroups) {
				total += g.size();
			}
			return total;
		}
	}
}
