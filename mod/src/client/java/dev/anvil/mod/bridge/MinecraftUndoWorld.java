package dev.anvil.mod.bridge;

import dev.anvil.core.tool.ToolContext;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads blocks on the client thread and restores them through the command queue. */
final class MinecraftUndoWorld implements UndoHistory.World {

	@Override
	public String dimension() {
		return GameThreadBridge.call(client ->
				client.level == null ? null : client.level.dimension().identifier().toString());
	}

	@Override
	public UndoHistory.Capture capture(List<UndoHistory.Box> boxes) {
		return GameThreadBridge.call(client -> {
			Level level = client.level;
			if (level == null) {
				return UndoHistory.Capture.failed("not in a world");
			}
			List<UndoHistory.Snapshot> snapshots = new ArrayList<>(boxes.size());
			for (UndoHistory.Box box : boxes) {
				for (int cx = box.minX() >> 4; cx <= box.maxX() >> 4; cx++) {
					for (int cz = box.minZ() >> 4; cz <= box.maxZ() >> 4; cz++) {
						// ClientLevel.hasChunk always says yes, and an unloaded chunk reads as air.
						if (level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) == null) {
							return UndoHistory.Capture.failed("chunk (" + cx + ", " + cz + ") is not loaded");
						}
					}
				}
				snapshots.add(read(level, box));
			}
			return new UndoHistory.Capture(snapshots, null);
		});
	}

	@Override
	public CommandDispatcher.DispatchResult send(List<String> commands, ToolContext context, String dimension) {
		return CommandDispatcher.dispatchAndAwait(commands, context, dimension);
	}

	private static UndoHistory.Snapshot read(Level level, UndoHistory.Box box) {
		Map<String, Integer> paletteMap = new LinkedHashMap<>();
		List<String> palette = new ArrayList<>();
		int[] voxels = new int[(int) box.volume()];
		boolean hasBlockEntities = false;
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		int idx = 0;
		for (int y = box.minY(); y <= box.maxY(); y++) {
			for (int z = box.minZ(); z <= box.maxZ(); z++) {
				for (int x = box.minX(); x <= box.maxX(); x++) {
					cursor.set(x, y, z);
					BlockState state = level.getBlockState(cursor);
					hasBlockEntities |= state.hasBlockEntity();
					voxels[idx++] = paletteMap.computeIfAbsent(exactStateSignature(state), key -> {
						palette.add(key);
						return palette.size() - 1;
					});
				}
			}
		}
		return new UndoHistory.Snapshot(box, palette.toArray(String[]::new), voxels, hasBlockEntities);
	}

	private static String exactStateSignature(BlockState state) {
		String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
		String shortId = id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
		StringBuilder sb = new StringBuilder(shortId);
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
}
