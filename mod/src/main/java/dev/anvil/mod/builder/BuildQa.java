package dev.anvil.mod.builder;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java deterministic structural QA for Minecraft regions (inspired by {@code blockwright.qa}
 * and {@code CRAFT}). Runs before expensive VLM critique so floating parts, unsupported blocks,
 * terrain gaps, and dark spawnable interiors are reported with exact {@code (x, y, z)} coordinates.
 */
public final class BuildQa {

	private static final int MAX_LISTED_ISSUES = 20;
	private static final int[][] CARDINAL_6 = {
			{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}
	};

	private BuildQa() {}

	public static QaReport inspect(QaRegion region) {
		int sx = region.sizeX();
		int sy = region.sizeY();
		int sz = region.sizeZ();
		int total = sx * sy * sz;

		int nonAirBlocks = 0;
		boolean[] solid = new boolean[total];
		for (int i = 0; i < total; i++) {
			String base = BlockStateBuilder.stripProperties(region.palette()[region.voxels()[i]]);
			if (!isAir(base)) {
				nonAirBlocks++;
			}
			solid[i] = isSolidLike(base);
		}

		List<FloatingComponent> floating = findFloatingComponents(region, solid);
		List<BlockIssue> unsupported = findUnsupportedBlocks(region, solid);
		List<BlockPos3> darkFloors = findDarkInteriorFloors(region, solid);
		int groundingGaps = countGroundingGaps(region, solid);

		return new QaReport(
				region.minX(),
				region.minY(),
				region.minZ(),
				region.maxX(),
				region.maxY(),
				region.maxZ(),
				nonAirBlocks,
				floating,
				unsupported,
				darkFloors,
				groundingGaps
		);
	}

	private static List<FloatingComponent> findFloatingComponents(QaRegion region, boolean[] solid) {
		int sx = region.sizeX();
		int sy = region.sizeY();
		int sz = region.sizeZ();
		int total = sx * sy * sz;
		boolean[] visited = new boolean[total];
		List<FloatingComponent> results = new ArrayList<>();
		Deque<Integer> queue = new ArrayDeque<>();

		for (int start = 0; start < total; start++) {
			if (!solid[start] || visited[start]) {
				continue;
			}
			visited[start] = true;
			queue.add(start);

			int count = 0;
			int minDx = sx;
			int minDy = sy;
			int minDz = sz;
			int maxDx = 0;
			int maxDy = 0;
			int maxDz = 0;
			boolean grounded = false;

			while (!queue.isEmpty()) {
				int idx = queue.removeFirst();
				int dx = idx % sx;
				int tmp = idx / sx;
				int dz = tmp % sz;
				int dy = tmp / sz;

				count++;
				if (dy == 0) {
					grounded = true;
				}
				minDx = Math.min(minDx, dx);
				minDy = Math.min(minDy, dy);
				minDz = Math.min(minDz, dz);
				maxDx = Math.max(maxDx, dx);
				maxDy = Math.max(maxDy, dy);
				maxDz = Math.max(maxDz, dz);

				for (int[] dir : CARDINAL_6) {
					int nx = dx + dir[0];
					int ny = dy + dir[1];
					int nz = dz + dir[2];
					if (nx < 0 || nx >= sx || ny < 0 || ny >= sy || nz < 0 || nz >= sz) {
						continue;
					}
					int nIdx = region.indexOf(nx, ny, nz);
					if (solid[nIdx] && !visited[nIdx]) {
						visited[nIdx] = true;
						queue.addLast(nIdx);
					}
				}
			}

			if (!grounded && results.size() < MAX_LISTED_ISSUES) {
				double spanX = (double) (maxDx - minDx + 1) / sx;
				double spanY = (double) (maxDy - minDy + 1) / sy;
				double spanZ = (double) (maxDz - minDz + 1) / sz;
				double maxSpan = Math.max(spanX, Math.max(spanY, spanZ));
				results.add(new FloatingComponent(
						count,
						round2(maxSpan),
						region.minX() + minDx,
						region.minY() + minDy,
						region.minZ() + minDz,
						region.minX() + maxDx,
						region.minY() + maxDy,
						region.minZ() + maxDz
				));
			}
		}
		return results;
	}

	private static List<BlockIssue> findUnsupportedBlocks(QaRegion region, boolean[] solid) {
		int sx = region.sizeX();
		int sy = region.sizeY();
		int sz = region.sizeZ();
		List<BlockIssue> issues = new ArrayList<>();

		for (int dy = 0; dy < sy && issues.size() < MAX_LISTED_ISSUES; dy++) {
			for (int dz = 0; dz < sz && issues.size() < MAX_LISTED_ISSUES; dz++) {
				for (int dx = 0; dx < sx && issues.size() < MAX_LISTED_ISSUES; dx++) {
					String sig = region.palette()[region.voxelAt(dx, dy, dz)];
					String base = BlockStateBuilder.stripProperties(sig);
					if (isAir(base)) {
						continue;
					}
					if (needsSolidBelow(base) && dy > 0 && !solid[region.indexOf(dx, dy - 1, dz)]) {
						if (!sig.contains("half=upper")) {
							issues.add(new BlockIssue(
									region.minX() + dx,
									region.minY() + dy,
									region.minZ() + dz,
									base,
									"missing solid block below"
							));
						}
					} else if (base.equals("lantern") || base.equals("soul_lantern")) {
						boolean hanging = sig.contains("hanging=true");
						int supportY = hanging ? dy + 1 : dy - 1;
						if (supportY >= 0 && supportY < sy && !solid[region.indexOf(dx, supportY, dz)]) {
							issues.add(new BlockIssue(
									region.minX() + dx,
									region.minY() + dy,
									region.minZ() + dz,
									base,
									hanging ? "hanging lantern missing block above" : "lantern missing block below"
							));
						}
					}
				}
			}
		}
		return issues;
	}

	private static List<BlockPos3> findDarkInteriorFloors(QaRegion region, boolean[] solid) {
		if (region.blockLight() == null || region.skyLight() == null) {
			return List.of();
		}
		int sx = region.sizeX();
		int sy = region.sizeY();
		int sz = region.sizeZ();
		List<BlockPos3> dark = new ArrayList<>();

		for (int dy = 0; dy < sy - 2 && dark.size() < MAX_LISTED_ISSUES; dy++) {
			for (int dz = 0; dz < sz && dark.size() < MAX_LISTED_ISSUES; dz++) {
				for (int dx = 0; dx < sx && dark.size() < MAX_LISTED_ISSUES; dx++) {
					int floorIdx = region.indexOf(dx, dy, dz);
					int feetIdx = region.indexOf(dx, dy + 1, dz);
					int headIdx = region.indexOf(dx, dy + 2, dz);
					if (!solid[floorIdx]) {
						continue;
					}
					String feetBase = BlockStateBuilder.stripProperties(region.palette()[region.voxels()[feetIdx]]);
					String headBase = BlockStateBuilder.stripProperties(region.palette()[region.voxels()[headIdx]]);
					if (!isAir(feetBase) || !isAir(headBase)) {
						continue;
					}
					if (region.blockLight()[feetIdx] == 0 && region.skyLight()[feetIdx] <= 4) {
						dark.add(new BlockPos3(region.minX() + dx, region.minY() + dy + 1, region.minZ() + dz));
					}
				}
			}
		}
		return dark;
	}

	/**
	 * Counts air gaps directly underneath the lowest layer that contains structural blocks
	 * above {@code minY}, helping detect buildings floating 1+ blocks above terrain.
	 */
	private static int countGroundingGaps(QaRegion region, boolean[] solid) {
		int sx = region.sizeX();
		int sy = region.sizeY();
		int sz = region.sizeZ();
		if (sy < 2) {
			return 0;
		}
		int lowestAboveBase = -1;
		for (int dy = 1; dy < sy && lowestAboveBase == -1; dy++) {
			for (int dz = 0; dz < sz && lowestAboveBase == -1; dz++) {
				for (int dx = 0; dx < sx; dx++) {
					if (solid[region.indexOf(dx, dy, dz)]) {
						lowestAboveBase = dy;
						break;
					}
				}
			}
		}
		if (lowestAboveBase == -1) {
			return 0;
		}
		int gaps = 0;
		for (int dz = 0; dz < sz; dz++) {
			for (int dx = 0; dx < sx; dx++) {
				boolean hasAbove = solid[region.indexOf(dx, lowestAboveBase, dz)];
				boolean hasBelow = solid[region.indexOf(dx, lowestAboveBase - 1, dz)];
				if (hasAbove && !hasBelow) {
					gaps++;
				}
			}
		}
		return gaps;
	}

	private static boolean isAir(String id) {
		return "air".equals(id) || "cave_air".equals(id) || "void_air".equals(id);
	}

	private static boolean isSolidLike(String rawId) {
		String id = rawId.toLowerCase(Locale.ROOT);
		if (isAir(id) || needsSolidBelow(id) || id.equals("water") || id.equals("lava")
				|| id.equals("fire") || id.equals("soul_fire")) {
			return false;
		}
		if (id.endsWith("_carpet") || id.endsWith("_torch") || id.equals("torch") || id.equals("soul_torch")
				|| id.endsWith("_flower") || id.equals("poppy") || id.equals("dandelion")
				|| id.endsWith("_sapling") || id.endsWith("_button")
				|| id.endsWith("_sign") || id.endsWith("_wall_sign") || id.endsWith("_hanging_sign")
				|| id.equals("lever") || id.equals("ladder") || id.equals("vine")
				|| id.equals("short_grass") || id.equals("tall_grass") || id.equals("fern")) {
			return false;
		}
		return true;
	}

	private static boolean needsSolidBelow(String rawId) {
		String id = rawId.toLowerCase(Locale.ROOT);
		return id.equals("torch")
				|| id.equals("soul_torch")
				|| id.equals("redstone_torch")
				|| id.endsWith("_carpet")
				|| id.endsWith("_door")
				|| id.endsWith("_pressure_plate")
				|| id.endsWith("_rail")
				|| id.equals("rail")
				|| id.equals("snow");
	}

	private static double round2(double v) {
		return Math.round(v * 100.0) / 100.0;
	}

	public record QaRegion(
			int minX,
			int minY,
			int minZ,
			int maxX,
			int maxY,
			int maxZ,
			String[] palette,
			int[] voxels,
			byte[] blockLight,
			byte[] skyLight
	) {
		public int sizeX() {
			return maxX - minX + 1;
		}

		public int sizeY() {
			return maxY - minY + 1;
		}

		public int sizeZ() {
			return maxZ - minZ + 1;
		}

		int indexOf(int dx, int dy, int dz) {
			return (dy * sizeZ() + dz) * sizeX() + dx;
		}

		int voxelAt(int dx, int dy, int dz) {
			return voxels[indexOf(dx, dy, dz)];
		}
	}

	public record FloatingComponent(
			int blockCount,
			double maxSpanFraction,
			int minX,
			int minY,
			int minZ,
			int maxX,
			int maxY,
			int maxZ
	) {}

	public record BlockIssue(int x, int y, int z, String block, String reason) {}

	public record BlockPos3(int x, int y, int z) {}

	public record QaReport(
			int minX,
			int minY,
			int minZ,
			int maxX,
			int maxY,
			int maxZ,
			int nonAirBlocks,
			List<FloatingComponent> floatingComponents,
			List<BlockIssue> unsupportedBlocks,
			List<BlockPos3> darkInteriorFloors,
			int groundingGapsAtBase
	) {
		public boolean hasIssues() {
			return !floatingComponents.isEmpty()
					|| !unsupportedBlocks.isEmpty()
					|| !darkInteriorFloors.isEmpty()
					|| groundingGapsAtBase > 0;
		}
	}
}
