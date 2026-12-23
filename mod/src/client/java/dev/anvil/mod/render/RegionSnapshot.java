package dev.anvil.mod.render;

import dev.anvil.mod.builder.RegionRenderer;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable game-thread snapshot of a world region plus a 1-block border so neighbor culling,
 * smooth ambient occlusion, and fence/stair/wall connections match the live world without holding
 * onto any {@link ClientLevel} reference during meshing or GPU upload.
 */
public final class RegionSnapshot {

	public static final int BORDER = 1;

	private final int minX;
	private final int minY;
	private final int minZ;
	private final int maxX;
	private final int maxY;
	private final int maxZ;

	private final int bufMinX;
	private final int bufMinY;
	private final int bufMinZ;
	private final int bufSizeX;
	private final int bufSizeY;
	private final int bufSizeZ;

	private final int worldMinY;
	private final int worldHeight;
	private final CardinalLighting cardinalLighting;

	private final BlockState[] states;
	private final byte[] blockLight;
	private final byte[] skyLight;
	private final int[] grassTints;
	private final int[] foliageTints;
	private final int[] dryFoliageTints;
	private final int[] waterTints;

	private RegionSnapshot(
			int minX,
			int minY,
			int minZ,
			int maxX,
			int maxY,
			int maxZ,
			int worldMinY,
			int worldHeight,
			CardinalLighting cardinalLighting,
			BlockState[] states,
			byte[] blockLight,
			byte[] skyLight,
			int[] grassTints,
			int[] foliageTints,
			int[] dryFoliageTints,
			int[] waterTints
	) {
		this.minX = minX;
		this.minY = minY;
		this.minZ = minZ;
		this.maxX = maxX;
		this.maxY = maxY;
		this.maxZ = maxZ;
		this.bufMinX = minX - BORDER;
		this.bufMinY = minY - BORDER;
		this.bufMinZ = minZ - BORDER;
		this.bufSizeX = (maxX - minX + 1) + BORDER * 2;
		this.bufSizeY = (maxY - minY + 1) + BORDER * 2;
		this.bufSizeZ = (maxZ - minZ + 1) + BORDER * 2;
		this.worldMinY = worldMinY;
		this.worldHeight = worldHeight;
		this.cardinalLighting = cardinalLighting != null ? cardinalLighting : CardinalLighting.DEFAULT;
		this.states = states;
		this.blockLight = blockLight;
		this.skyLight = skyLight;
		this.grassTints = grassTints;
		this.foliageTints = foliageTints;
		this.dryFoliageTints = dryFoliageTints;
		this.waterTints = waterTints;
	}

	/** Captures the given inclusive region plus a 1-block border from the live client level. */
	public static RegionSnapshot capture(
			ClientLevel level,
			int minX,
			int minY,
			int minZ,
			int maxX,
			int maxY,
			int maxZ
	) {
		int bufMinX = minX - BORDER;
		int bufMinY = minY - BORDER;
		int bufMinZ = minZ - BORDER;
		int bufSizeX = (maxX - minX + 1) + BORDER * 2;
		int bufSizeY = (maxY - minY + 1) + BORDER * 2;
		int bufSizeZ = (maxZ - minZ + 1) + BORDER * 2;
		int total = bufSizeX * bufSizeY * bufSizeZ;
		int columnCount = bufSizeX * bufSizeZ;

		BlockState[] states = new BlockState[total];
		byte[] blockLight = new byte[total];
		byte[] skyLight = new byte[total];
		int[] grassTints = new int[columnCount];
		int[] foliageTints = new int[columnCount];
		int[] dryFoliageTints = new int[columnCount];
		int[] waterTints = new int[columnCount];

		int worldMinY = level.getMinY();
		int worldMaxY = level.getMaxY() - 1;
		int sampleTintY = Math.max(worldMinY, Math.min(worldMaxY, (minY + maxY) / 2));
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

		for (int dz = 0; dz < bufSizeZ; dz++) {
			int wz = bufMinZ + dz;
			for (int dx = 0; dx < bufSizeX; dx++) {
				int wx = bufMinX + dx;
				int col = dz * bufSizeX + dx;
				cursor.set(wx, sampleTintY, wz);
				grassTints[col] = level.getBlockTint(cursor, BiomeColors.GRASS_COLOR_RESOLVER);
				foliageTints[col] = level.getBlockTint(cursor, BiomeColors.FOLIAGE_COLOR_RESOLVER);
				dryFoliageTints[col] = level.getBlockTint(cursor, BiomeColors.DRY_FOLIAGE_COLOR_RESOLVER);
				waterTints[col] = level.getBlockTint(cursor, BiomeColors.WATER_COLOR_RESOLVER);
			}
		}

		BlockState air = Blocks.AIR.defaultBlockState();
		int idx = 0;
		for (int dy = 0; dy < bufSizeY; dy++) {
			int wy = bufMinY + dy;
			boolean inBuildHeight = wy >= worldMinY && wy <= worldMaxY;
			for (int dz = 0; dz < bufSizeZ; dz++) {
				int wz = bufMinZ + dz;
				for (int dx = 0; dx < bufSizeX; dx++) {
					int wx = bufMinX + dx;
					if (!inBuildHeight || !level.hasChunk(wx >> 4, wz >> 4)) {
						states[idx] = air;
						blockLight[idx] = 0;
						skyLight[idx] = 15;
					} else {
						cursor.set(wx, wy, wz);
						states[idx] = level.getBlockState(cursor);
						blockLight[idx] = (byte) level.getBrightness(LightLayer.BLOCK, cursor);
						skyLight[idx] = (byte) level.getBrightness(LightLayer.SKY, cursor);
					}
					idx++;
				}
			}
		}

		return new RegionSnapshot(
				minX,
				minY,
				minZ,
				maxX,
				maxY,
				maxZ,
				worldMinY,
				level.getHeight(),
				level.cardinalLighting(),
				states,
				blockLight,
				skyLight,
				grassTints,
				foliageTints,
				dryFoliageTints,
				waterTints
		);
	}

	public int minX() {
		return minX;
	}

	public int minY() {
		return minY;
	}

	public int minZ() {
		return minZ;
	}

	public int maxX() {
		return maxX;
	}

	public int maxY() {
		return maxY;
	}

	public int maxZ() {
		return maxZ;
	}

	public int sizeX() {
		return maxX - minX + 1;
	}

	public int sizeY() {
		return maxY - minY + 1;
	}

	public int sizeZ() {
		return maxZ - minZ + 1;
	}

	public int worldMinY() {
		return worldMinY;
	}

	public int worldHeight() {
		return worldHeight;
	}

	public CardinalLighting cardinalLighting() {
		return cardinalLighting;
	}

	public boolean inSnapshot(int wx, int wy, int wz) {
		int dx = wx - bufMinX;
		int dy = wy - bufMinY;
		int dz = wz - bufMinZ;
		return dx >= 0 && dx < bufSizeX && dy >= 0 && dy < bufSizeY && dz >= 0 && dz < bufSizeZ;
	}

	public BlockState rawBlockState(int wx, int wy, int wz) {
		if (!inSnapshot(wx, wy, wz)) {
			return Blocks.AIR.defaultBlockState();
		}
		return states[voxelIndex(wx, wy, wz)];
	}

	public int blockLight(int wx, int wy, int wz) {
		if (!inSnapshot(wx, wy, wz)) {
			return 0;
		}
		return blockLight[voxelIndex(wx, wy, wz)] & 0xFF;
	}

	public int skyLight(int wx, int wy, int wz) {
		if (!inSnapshot(wx, wy, wz)) {
			return 15;
		}
		return skyLight[voxelIndex(wx, wy, wz)] & 0xFF;
	}

	public int tint(int wx, int wy, int wz, ColorResolver resolver) {
		int dx = Math.max(0, Math.min(bufSizeX - 1, wx - bufMinX));
		int dz = Math.max(0, Math.min(bufSizeZ - 1, wz - bufMinZ));
		int col = dz * bufSizeX + dx;
		if (resolver == BiomeColors.GRASS_COLOR_RESOLVER) {
			return grassTints[col];
		}
		if (resolver == BiomeColors.FOLIAGE_COLOR_RESOLVER) {
			return foliageTints[col];
		}
		if (resolver == BiomeColors.DRY_FOLIAGE_COLOR_RESOLVER) {
			return dryFoliageTints[col];
		}
		if (resolver == BiomeColors.WATER_COLOR_RESOLVER) {
			return waterTints[col];
		}
		return 0xFFFFFF;
	}

	/**
	 * Converts the core {@code [minX..maxX, minY..maxY, minZ..maxZ]} region into a paletted
	 * {@link RegionRenderer.RegionData} for lazy software-renderer fallback.
	 */
	public RegionRenderer.RegionData toRegionData() {
		Map<String, Integer> paletteMap = new LinkedHashMap<>();
		List<String> palette = new ArrayList<>();
		int[] voxels = new int[sizeX() * sizeY() * sizeZ()];
		int idx = 0;
		for (int y = minY; y <= maxY; y++) {
			for (int z = minZ; z <= maxZ; z++) {
				for (int x = minX; x <= maxX; x++) {
					String sig = exactStateSignature(rawBlockState(x, y, z));
					Integer pIdx = paletteMap.get(sig);
					if (pIdx == null) {
						pIdx = palette.size();
						paletteMap.put(sig, pIdx);
						palette.add(sig);
					}
					voxels[idx++] = pIdx;
				}
			}
		}
		return new RegionRenderer.RegionData(
				minX, minY, minZ, maxX, maxY, maxZ, palette.toArray(String[]::new), voxels
		);
	}

	private static String exactStateSignature(BlockState state) {
		String fullId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
		String id = fullId.startsWith("minecraft:") ? fullId.substring("minecraft:".length()) : fullId;
		StringBuilder sb = new StringBuilder(id);
		boolean[] first = {true};
		state.getValues().forEach(entry -> {
			sb.append(first[0] ? '[' : ',');
			first[0] = false;
			sb.append(entry.property().getName()).append('=').append(entry.valueName());
		});
		if (!first[0]) {
			sb.append(']');
		}
		return sb.toString();
	}

	private int voxelIndex(int wx, int wy, int wz) {
		int dx = wx - bufMinX;
		int dy = wy - bufMinY;
		int dz = wz - bufMinZ;
		return (dy * bufSizeZ + dz) * bufSizeX + dx;
	}
}
