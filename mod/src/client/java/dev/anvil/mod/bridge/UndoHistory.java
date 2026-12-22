package dev.anvil.mod.bridge;

import dev.anvil.core.tool.ToolContext;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bounded, paletted in-memory undo stack for mutating world edits.
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>Cleared on disconnect so snapshots never leak across worlds/servers.</li>
 *   <li>Dimension-checked on undo so a snapshot is never restored into a different dimension.</li>
 *   <li>Rejects unloaded chunks before snapshotting instead of recording fake air.</li>
 *   <li>Warns explicitly when a box contained block entities (NBT is not captured).</li>
 * </ul>
 */
public final class UndoHistory {

	static final int MAX_SNAPSHOTS = 20;
	static final int MAX_TOTAL_VOXELS = 200_000;
	private static final int MAX_SNAPSHOT_VOXELS = 32_768;

	private static final Object LOCK = new Object();
	private static final Deque<Snapshot> STACK = new ArrayDeque<>();
	private static int totalVoxels = 0;

	private UndoHistory() {}

	public static void register() {
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> clear());
	}

	public static void clear() {
		synchronized (LOCK) {
			STACK.clear();
			totalVoxels = 0;
		}
	}

	public static int size() {
		synchronized (LOCK) {
			return STACK.size();
		}
	}

	/**
	 * Captures an inclusive box on the Minecraft client thread before mutating it.
	 */
	public static CaptureOutcome capture(String label, int x1, int y1, int z1, int x2, int y2, int z2) {
		int minX = Math.min(x1, x2);
		int maxX = Math.max(x1, x2);
		int minY = Math.min(y1, y2);
		int maxY = Math.max(y1, y2);
		int minZ = Math.min(z1, z2);
		int maxZ = Math.max(z1, z2);

		long sx = Math.abs((long) maxX - minX) + 1;
		long sy = Math.abs((long) maxY - minY) + 1;
		long sz = Math.abs((long) maxZ - minZ) + 1;
		if (sx > MAX_SNAPSHOT_VOXELS
				|| sy > MAX_SNAPSHOT_VOXELS
				|| sz > MAX_SNAPSHOT_VOXELS
				|| sx > MAX_SNAPSHOT_VOXELS / sy
				|| (sx * sy) > MAX_SNAPSHOT_VOXELS / sz) {
			return CaptureOutcome.skipped("Undo snapshot skipped: box exceeds max " + MAX_SNAPSHOT_VOXELS + " blocks.");
		}
		long volume = sx * sy * sz;

		return GameThreadBridge.call(client -> {
			Level level = client.level;
			if (level == null) {
				return CaptureOutcome.skipped("Undo snapshot skipped: not in a world.");
			}

			int minChunkX = minX >> 4;
			int maxChunkX = maxX >> 4;
			int minChunkZ = minZ >> 4;
			int maxChunkZ = maxZ >> 4;
			for (int cx = minChunkX; cx <= maxChunkX; cx++) {
				for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
					if (!level.hasChunk(cx, cz)) {
						return CaptureOutcome.skipped("Undo snapshot skipped: chunk (" + cx + ", " + cz + ") is not loaded.");
					}
				}
			}

			Map<String, Integer> paletteMap = new LinkedHashMap<>();
			List<String> palette = new ArrayList<>();
			int[] voxels = new int[(int) volume];
			boolean hasBlockEntities = false;
			BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
			int idx = 0;

			for (int y = minY; y <= maxY; y++) {
				for (int z = minZ; z <= maxZ; z++) {
					for (int x = minX; x <= maxX; x++) {
						cursor.set(x, y, z);
						if (!hasBlockEntities && level.getBlockEntity(cursor) != null) {
							hasBlockEntities = true;
						}
						String sig = exactStateSignature(level.getBlockState(cursor));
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

			String dimension = level.dimension().identifier().toString();
			Snapshot snapshot = new Snapshot(
					label,
					dimension,
					minX,
					minY,
					minZ,
					maxX,
					maxY,
					maxZ,
					palette.toArray(String[]::new),
					voxels,
					hasBlockEntities
			);
			push(snapshot);

			String warning = hasBlockEntities
					? "Note: region contained block entities; undo restores block states only (not container/sign NBT)."
					: "";
			return new CaptureOutcome(true, warning);
		});
	}

	/**
	 * Restores the most recent snapshot matching the player's current dimension.
	 */
	public static UndoOutcome undoLatest(ToolContext context) {
		String currentDimension = GameThreadBridge.call(client ->
				client.level == null ? null : client.level.dimension().identifier().toString());
		if (currentDimension == null) {
			return new UndoOutcome(false, "Not connected to a world.");
		}

		Snapshot snapshot;
		synchronized (LOCK) {
			snapshot = STACK.peekLast();
			if (snapshot == null) {
				return new UndoOutcome(false, "Nothing to undo.");
			}
			if (!snapshot.dimension().equals(currentDimension)) {
				return new UndoOutcome(
						false,
						"Top undo snapshot is from dimension '" + snapshot.dimension()
								+ "', not current dimension '" + currentDimension + "'."
				);
			}
			STACK.removeLast();
			totalVoxels -= snapshot.voxels().length;
		}

		List<String> commands = compileRestoreCommands(snapshot);
		CommandDispatcher.DispatchResult result = CommandDispatcher.dispatchAndAwait(commands, context);
		if (result.cancelled()) {
			if (result.dispatched() == 0) {
				push(snapshot);
			}
			return new UndoOutcome(false, "Undo cancelled after " + result.dispatched() + "/" + result.total() + " commands.");
		}
		String note = snapshot.hasBlockEntities()
				? " (block states restored; NBT for chests/signs was not saved)"
				: "";
		return new UndoOutcome(
				true,
				"Undid " + snapshot.label() + " (" + result.dispatched() + " commands)" + note + "."
		);
	}

	static void push(Snapshot snapshot) {
		synchronized (LOCK) {
			STACK.addLast(snapshot);
			totalVoxels += snapshot.voxels().length;
			while (STACK.size() > MAX_SNAPSHOTS || (totalVoxels > MAX_TOTAL_VOXELS && STACK.size() > 1)) {
				Snapshot evicted = STACK.removeFirst();
				totalVoxels -= evicted.voxels().length;
			}
		}
	}

	static List<String> compileRestoreCommands(Snapshot s) {
		List<String> commands = new ArrayList<>();
		int cursor = 0;
		for (int y = s.minY(); y <= s.maxY(); y++) {
			for (int z = s.minZ(); z <= s.maxZ(); z++) {
				int x = s.minX();
				while (x <= s.maxX()) {
					int pIdx = s.voxels()[cursor];
					String block = s.palette()[pIdx];
					int runStart = x;
					while (x + 1 <= s.maxX() && s.voxels()[cursor + 1] == pIdx) {
						x++;
						cursor++;
					}
					if (runStart == x) {
						commands.add("setblock " + x + " " + y + " " + z + " " + block);
					} else {
						commands.add("fill " + runStart + " " + y + " " + z + " " + x + " " + y + " " + z + " " + block);
					}
					x++;
					cursor++;
				}
			}
		}
		return commands;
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

	record Snapshot(
			String label,
			String dimension,
			int minX,
			int minY,
			int minZ,
			int maxX,
			int maxY,
			int maxZ,
			String[] palette,
			int[] voxels,
			boolean hasBlockEntities
	) {}

	public record CaptureOutcome(boolean captured, String warning) {
		public static CaptureOutcome skipped(String reason) {
			return new CaptureOutcome(false, reason);
		}
	}

	public record UndoOutcome(boolean success, String message) {}
}
