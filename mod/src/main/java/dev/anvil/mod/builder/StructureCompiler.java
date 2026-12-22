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

	public static final int MAX_COMPILED_COMMANDS = 1_024;
	private static final int MAX_SPAN = 48;
	private static final int MAX_HEIGHT = 24;
	private static final int MAX_OVERHANG = 3;

	private StructureCompiler() {}

	/**
	 * Compiles a rectangular room with flush floor, hollow walls, optional corner pillars,
	 * paired door opening on {@code doorSide}, and optional window band.
	 */
	public static CompiledBuild compileBoxRoom(
			int minX,
			int floorY,
			int minZ,
			int widthX,
			int depthZ,
			int wallHeight,
			String floorBlock,
			String wallBlock,
			String pillarBlock,
			String doorBlock,
			Facing doorSide,
			String windowBlock
	) {
		validateSpan(widthX, "widthX", 3, MAX_SPAN);
		validateSpan(depthZ, "depthZ", 3, MAX_SPAN);
		validateSpan(wallHeight, "wallHeight", 2, MAX_HEIGHT);
		Objects.requireNonNull(floorBlock, "floorBlock must not be null");
		Objects.requireNonNull(wallBlock, "wallBlock must not be null");

		int maxX = minX + widthX - 1;
		int maxZ = minZ + depthZ - 1;
		int topY = floorY + wallHeight;

		List<List<String>> groups = new ArrayList<>();
		// Clear interior first, then place floor and wall ring.
		addSingle(groups, fillCmd(minX, floorY, minZ, maxX, floorY, maxZ, floorBlock));
		addSingle(groups, fillCmd(minX, floorY + 1, minZ, maxX, topY, maxZ, "air"));
		addSingle(groups, fillCmd(minX, floorY + 1, minZ, maxX, topY, maxZ, wallBlock + " hollow"));
		// Clear hollow ceiling back to air so the roof sits cleanly on the walls.
		if (widthX >= 3 && depthZ >= 3) {
			addSingle(groups, fillCmd(minX + 1, topY, minZ + 1, maxX - 1, topY, maxZ - 1, "air"));
		}

		// Corner pillars for depth.
		if (pillarBlock != null && !pillarBlock.isBlank()) {
			String pillar = pillarBlock.contains("[") ? pillarBlock : BlockStateBuilder.log(pillarBlock, "y");
			addSingle(groups, fillCmd(minX, floorY + 1, minZ, minX, topY, minZ, pillar));
			addSingle(groups, fillCmd(maxX, floorY + 1, minZ, maxX, topY, minZ, pillar));
			addSingle(groups, fillCmd(minX, floorY + 1, maxZ, minX, topY, maxZ, pillar));
			addSingle(groups, fillCmd(maxX, floorY + 1, maxZ, maxX, topY, maxZ, pillar));
		}

		// Optional windows centered on each wall.
		if (windowBlock != null && !windowBlock.isBlank() && wallHeight >= 3) {
			int winY = floorY + 2;
			if (widthX >= 5) {
				addSingle(groups, fillCmd(minX + 2, winY, minZ, maxX - 2, winY, minZ, windowBlock));
				addSingle(groups, fillCmd(minX + 2, winY, maxZ, maxX - 2, winY, maxZ, windowBlock));
			}
			if (depthZ >= 5) {
				addSingle(groups, fillCmd(minX, winY, minZ + 2, minX, winY, maxZ - 2, windowBlock));
				addSingle(groups, fillCmd(maxX, winY, minZ + 2, maxX, winY, maxZ - 2, windowBlock));
			}
		}

		// Paired door opening centered on the requested wall (hinged flush on the outer face).
		if (doorBlock != null && !doorBlock.isBlank() && doorSide != null) {
			int dx;
			int dz;
			switch (doorSide) {
				case NORTH -> {
					dx = minX + widthX / 2;
					dz = minZ;
				}
				case SOUTH -> {
					dx = minX + widthX / 2;
					dz = maxZ;
				}
				case WEST -> {
					dx = minX;
					dz = minZ + depthZ / 2;
				}
				case EAST -> {
					dx = maxX;
					dz = minZ + depthZ / 2;
				}
				default -> throw new IllegalStateException("Unexpected facing: " + doorSide);
			}
			groups.add(BlockStateBuilder.doorPair(doorBlock, dx, floorY + 1, dz, doorSide.opposite()));
		}

		return new CompiledBuild(minX, floorY, minZ, maxX, topY, maxZ, groups);
	}

	/**
	 * Compiles a gable roof with deterministic stair orientation following Cairn's rules:
	 * <ul>
	 *   <li>Ridge runs along the longer horizontal axis (tie breaks to X).</li>
	 *   <li>Slope stairs are {@code half=bottom, shape=straight} facing toward the ridge.</li>
	 *   <li>Odd span caps the apex with {@code ridgeBlock} (slab/full block).</li>
	 *   <li>Even span seats two {@code half=top} stairs facing outward to avoid undercuts.</li>
	 * </ul>
	 */
	public static CompiledBuild compileGableRoof(
			int minX,
			int baseY,
			int minZ,
			int widthX,
			int depthZ,
			int overhang,
			String stairBlock,
			String gableFillBlock,
			String ridgeBlock,
			String axisOverride
	) {
		validateSpan(widthX, "widthX", 2, MAX_SPAN);
		validateSpan(depthZ, "depthZ", 2, MAX_SPAN);
		if (overhang < 0 || overhang > MAX_OVERHANG) {
			throw new IllegalArgumentException("overhang must be between 0 and " + MAX_OVERHANG + ", got " + overhang);
		}
		Objects.requireNonNull(stairBlock, "stairBlock must not be null");

		int rx1 = minX - overhang;
		int rx2 = minX + widthX - 1 + overhang;
		int rz1 = minZ - overhang;
		int rz2 = minZ + depthZ - 1 + overhang;
		int rWidthX = rx2 - rx1 + 1;
		int rDepthZ = rz2 - rz1 + 1;

		boolean ridgeAlongX;
		if (axisOverride != null && !axisOverride.isBlank()) {
			String norm = axisOverride.trim().toLowerCase(java.util.Locale.ROOT);
			if (!"x".equals(norm) && !"z".equals(norm)) {
				throw new IllegalArgumentException("axis must be 'x' or 'z', got '" + axisOverride + "'");
			}
			ridgeAlongX = "x".equals(norm);
		} else {
			ridgeAlongX = rWidthX >= rDepthZ;
		}

		int shortSpan = ridgeAlongX ? rDepthZ : rWidthX;
		int layers = (shortSpan + 1) / 2;
		int maxY = baseY + layers - 1;
		List<List<String>> groups = new ArrayList<>();

		for (int layer = 0; layer < layers; layer++) {
			int y = baseY + layer;
			if (ridgeAlongX) {
				int zNeg = rz1 + layer;
				int zPos = rz2 - layer;
				if (zNeg == zPos) {
					// Odd span apex: prefer explicit ridgeBlock or symmetric gableFillBlock.
					String cap = (ridgeBlock != null && !ridgeBlock.isBlank())
							? ridgeBlock
							: (gableFillBlock != null && !gableFillBlock.isBlank()
									? gableFillBlock
									: BlockStateBuilder.stair(stairBlock, Facing.SOUTH, "top", "straight"));
					addSingle(groups, fillCmd(rx1, y, zNeg, rx2, y, zNeg, cap));
				} else if (zNeg + 1 == zPos && layer == layers - 1) {
					// Even span apex: face outward to avoid 0.5x0.5 undercuts on both outer faces.
					String nApex = BlockStateBuilder.stair(stairBlock, Facing.NORTH, "top", "straight");
					String sApex = BlockStateBuilder.stair(stairBlock, Facing.SOUTH, "top", "straight");
					addSingle(groups, fillCmd(rx1, y, zNeg, rx2, y, zNeg, nApex));
					addSingle(groups, fillCmd(rx1, y, zPos, rx2, y, zPos, sApex));
				} else {
					String negSlope = BlockStateBuilder.stair(stairBlock, Facing.SOUTH, "bottom", "straight");
					String posSlope = BlockStateBuilder.stair(stairBlock, Facing.NORTH, "bottom", "straight");
					addSingle(groups, fillCmd(rx1, y, zNeg, rx2, y, zNeg, negSlope));
					addSingle(groups, fillCmd(rx1, y, zPos, rx2, y, zPos, posSlope));
					// Optional gable triangle infill at the authored wall ends.
					if (gableFillBlock != null && !gableFillBlock.isBlank() && zNeg + 1 <= zPos - 1) {
						int gz1 = Math.max(zNeg + 1, minZ);
						int gz2 = Math.min(zPos - 1, minZ + depthZ - 1);
						if (gz1 <= gz2) {
							addSingle(groups, fillCmd(minX, y, gz1, minX, y, gz2, gableFillBlock));
							addSingle(groups, fillCmd(minX + widthX - 1, y, gz1, minX + widthX - 1, y, gz2, gableFillBlock));
						}
					}
				}
			} else {
				int xNeg = rx1 + layer;
				int xPos = rx2 - layer;
				if (xNeg == xPos) {
					String cap = (ridgeBlock != null && !ridgeBlock.isBlank())
							? ridgeBlock
							: (gableFillBlock != null && !gableFillBlock.isBlank()
									? gableFillBlock
									: BlockStateBuilder.stair(stairBlock, Facing.EAST, "top", "straight"));
					addSingle(groups, fillCmd(xNeg, y, rz1, xNeg, y, rz2, cap));
				} else if (xNeg + 1 == xPos && layer == layers - 1) {
					String wApex = BlockStateBuilder.stair(stairBlock, Facing.WEST, "top", "straight");
					String eApex = BlockStateBuilder.stair(stairBlock, Facing.EAST, "top", "straight");
					addSingle(groups, fillCmd(xNeg, y, rz1, xNeg, y, rz2, wApex));
					addSingle(groups, fillCmd(xPos, y, rz1, xPos, y, rz2, eApex));
				} else {
					String negSlope = BlockStateBuilder.stair(stairBlock, Facing.EAST, "bottom", "straight");
					String posSlope = BlockStateBuilder.stair(stairBlock, Facing.WEST, "bottom", "straight");
					addSingle(groups, fillCmd(xNeg, y, rz1, xNeg, y, rz2, negSlope));
					addSingle(groups, fillCmd(xPos, y, rz1, xPos, y, rz2, posSlope));
					if (gableFillBlock != null && !gableFillBlock.isBlank() && xNeg + 1 <= xPos - 1) {
						int gx1 = Math.max(xNeg + 1, minX);
						int gx2 = Math.min(xPos - 1, minX + widthX - 1);
						if (gx1 <= gx2) {
							addSingle(groups, fillCmd(gx1, y, minZ, gx2, y, minZ, gableFillBlock));
							addSingle(groups, fillCmd(gx1, y, minZ + depthZ - 1, gx2, y, minZ + depthZ - 1, gableFillBlock));
						}
					}
				}
			}
		}

		checkCommandCap(groups);
		return new CompiledBuild(rx1, baseY, rz1, rx2, maxY, rz2, groups);
	}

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
		return new CompiledBuild(
				originX,
				originY,
				originZ,
				originX + rotWidth - 1,
				originY + layers.size() - 1,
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
