package dev.anvil.mod.render;

import dev.anvil.mod.builder.GlobMatcher;

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link BlockAndTintGetter} backed by a {@link RegionSnapshot}. Any block above {@code cutY} or
 * matching {@code hideGlobs} is presented as air, giving instant zero-cost cutaways and hide
 * filters while keeping accurate neighbor culling and smooth ambient occlusion.
 */
public final class RegionBlockView implements BlockAndTintGetter {

	private static final BlockState AIR = Blocks.AIR.defaultBlockState();
	private static final FluidState EMPTY_FLUID = Fluids.EMPTY.defaultFluidState();

	private final RegionSnapshot snapshot;
	private final int effectiveMaxY;
	private final List<String> hideGlobs;
	private final boolean inspectionLighting;
	private final Map<BlockState, Boolean> hiddenCache = new IdentityHashMap<>();

	public RegionBlockView(
			RegionSnapshot snapshot,
			Integer cutY,
			List<String> hideGlobs,
			boolean inspectionLighting
	) {
		this.snapshot = snapshot;
		this.effectiveMaxY = cutY == null
				? snapshot.maxY()
				: Math.min(snapshot.maxY(), Math.max(snapshot.minY(), cutY));
		this.hideGlobs = hideGlobs == null ? List.of() : List.copyOf(hideGlobs);
		this.inspectionLighting = inspectionLighting;
	}

	public RegionSnapshot snapshot() {
		return snapshot;
	}

	public int effectiveMaxY() {
		return effectiveMaxY;
	}

	public boolean isHidden(BlockState state) {
		if (state == null || state.isAir()) {
			return true;
		}
		if (hideGlobs.isEmpty()) {
			return false;
		}
		return hiddenCache.computeIfAbsent(state, s -> {
			String full = BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString();
			int colon = full.indexOf(':');
			String shortName = colon >= 0 ? full.substring(colon + 1) : full;
			return GlobMatcher.matchesAny(shortName, hideGlobs) || GlobMatcher.matchesAny(full, hideGlobs);
		});
	}

	@Override
	public BlockState getBlockState(BlockPos pos) {
		if (pos.getY() > effectiveMaxY) {
			return AIR;
		}
		BlockState raw = snapshot.rawBlockState(pos.getX(), pos.getY(), pos.getZ());
		return isHidden(raw) ? AIR : raw;
	}

	@Override
	public FluidState getFluidState(BlockPos pos) {
		if (pos.getY() > effectiveMaxY) {
			return EMPTY_FLUID;
		}
		BlockState raw = snapshot.rawBlockState(pos.getX(), pos.getY(), pos.getZ());
		if (isHidden(raw)) {
			return EMPTY_FLUID;
		}
		return raw.getFluidState();
	}

	@Override
	public BlockEntity getBlockEntity(BlockPos pos) {
		return null;
	}

	@Override
	public LevelLightEngine getLightEngine() {
		return null;
	}

	@Override
	public int getBrightness(LightLayer layer, BlockPos pos) {
		if (inspectionLighting) {
			return 15;
		}
		return layer == LightLayer.BLOCK
				? snapshot.blockLight(pos.getX(), pos.getY(), pos.getZ())
				: snapshot.skyLight(pos.getX(), pos.getY(), pos.getZ());
	}

	@Override
	public int getRawBrightness(BlockPos pos, int amount) {
		if (inspectionLighting) {
			return 15;
		}
		int sky = snapshot.skyLight(pos.getX(), pos.getY(), pos.getZ()) - amount;
		int block = snapshot.blockLight(pos.getX(), pos.getY(), pos.getZ());
		return Math.max(0, Math.max(sky, block));
	}

	@Override
	public boolean canSeeSky(BlockPos pos) {
		if (inspectionLighting) {
			return true;
		}
		return snapshot.skyLight(pos.getX(), pos.getY(), pos.getZ()) >= 15;
	}

	@Override
	public int getHeight() {
		return snapshot.worldHeight();
	}

	@Override
	public int getMinY() {
		return snapshot.worldMinY();
	}

	@Override
	public CardinalLighting cardinalLighting() {
		return inspectionLighting ? CardinalLighting.DEFAULT : snapshot.cardinalLighting();
	}

	@Override
	public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
		return snapshot.tint(pos.getX(), pos.getY(), pos.getZ(), colorResolver);
	}
}
