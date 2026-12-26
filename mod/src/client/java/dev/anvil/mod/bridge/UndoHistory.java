package dev.anvil.mod.bridge;

import dev.anvil.core.tool.ToolContext;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * In-memory undo and redo for the agent's world edits, grouped by player request. All tabs share one
 * world, so they share one history.
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>Every edit is recorded. One that cannot be reverted ends the history there, because restoring
 *       anything older could overwrite it.</li>
 *   <li>Never restores over a newer edit that belongs to another request.</li>
 *   <li>Cleared on disconnect, and dimension-checked before restoring.</li>
 *   <li>Block states only: container, sign, and entity data are not captured.</li>
 * </ul>
 */
public final class UndoHistory {

	static final int MAX_EDITS = 200;
	static final int MAX_EDIT_VOXELS = 500_000;
	static final int MAX_TOTAL_VOXELS = 2_000_000;
	/** Blocks read per game-thread pass, so a large capture does not freeze a frame. */
	static final int CAPTURE_SLICE_VOXELS = 32_768;
	/** Restore commands per dispatch, small enough to finish within the dispatcher's timeout. */
	static final int RESTORE_BATCH = 256;

	private static final ThreadLocal<Request> CURRENT = new ThreadLocal<>();

	/** The Minecraft side, separated so the history rules can run without a game. */
	public interface World {
		/** The player's dimension, or {@code null} when not in a world. */
		String dimension();

		/** Reads every box, or none of them. */
		Capture capture(List<Box> boxes);

		/** Stops, reporting it as cancelled, if the player is not or no longer in {@code dimension}. */
		CommandDispatcher.DispatchResult send(List<String> commands, ToolContext context, String dimension);
	}

	/** One player request. Edits made while serving it are undone together. */
	public static final class Request {
		private final int tabId;

		public Request(int tabId) {
			this.tabId = tabId;
		}
	}

	/** An inclusive box of blocks. */
	public record Box(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
		public static Box of(int x1, int y1, int z1, int x2, int y2, int z2) {
			return new Box(Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2),
					Math.max(x1, x2), Math.max(y1, y2), Math.max(z1, z2));
		}

		public static Box at(int x, int y, int z) {
			return new Box(x, y, z, x, y, z);
		}

		/** Saturates above the capture cap instead of overflowing. */
		long volume() {
			long volume = 1;
			for (long side : new long[]{(long) maxX - minX + 1, (long) maxY - minY + 1, (long) maxZ - minZ + 1}) {
				if (side > MAX_EDIT_VOXELS / volume) {
					return MAX_EDIT_VOXELS + 1L;
				}
				volume *= side;
			}
			return volume;
		}

		boolean overlaps(Box o) {
			return minX <= o.maxX && maxX >= o.minX
					&& minY <= o.maxY && maxY >= o.minY
					&& minZ <= o.maxZ && maxZ >= o.minZ;
		}

		/** Halves the box until each piece fits, keeping lower layers first so supports are restored first. */
		void slice(int maxVoxels, List<Box> out) {
			if (volume() <= maxVoxels) {
				out.add(this);
			} else if (maxY > minY) {
				int mid = Math.floorDiv(minY + maxY, 2);
				new Box(minX, minY, minZ, maxX, mid, maxZ).slice(maxVoxels, out);
				new Box(minX, mid + 1, minZ, maxX, maxY, maxZ).slice(maxVoxels, out);
			} else if (maxZ > minZ) {
				int mid = Math.floorDiv(minZ + maxZ, 2);
				new Box(minX, minY, minZ, maxX, maxY, mid).slice(maxVoxels, out);
				new Box(minX, minY, mid + 1, maxX, maxY, maxZ).slice(maxVoxels, out);
			} else {
				int mid = Math.floorDiv(minX + maxX, 2);
				new Box(minX, minY, minZ, mid, maxY, maxZ).slice(maxVoxels, out);
				new Box(mid + 1, minY, minZ, maxX, maxY, maxZ).slice(maxVoxels, out);
			}
		}
	}

	/** Paletted block states of a box, in (y, z, x) order. */
	record Snapshot(Box box, String[] palette, int[] voxels, boolean hasBlockEntities) {}

	/** @param failure why nothing was captured, or {@code null} */
	record Capture(List<Snapshot> snapshots, String failure) {
		static Capture failed(String reason) {
			return new Capture(List.of(), reason);
		}
	}

	/** @param note what the model should know about undoing this edit, or {@code ""} */
	public record Applied(CommandDispatcher.DispatchResult result, String note) {}

	/** @param modelNote what to tell the model about the changed world, or {@code null} if nothing changed */
	public record Outcome(boolean success, String message, String modelNote) {
		static Outcome refused(String message) {
			return new Outcome(false, message, null);
		}
	}

	private record Edit(Request request, String label, String dimension, List<Box> regions, List<Snapshot> before) {
		int voxels() {
			return before.stream().mapToInt(s -> s.voxels().length).sum();
		}

		boolean overlaps(Edit other) {
			return dimension.equals(other.dimension)
					&& regions.stream().anyMatch(a -> other.regions.stream().anyMatch(a::overlaps));
		}
	}

	/** Why history ends below the oldest edit, and which requests lost changes to that. */
	private record Floor(String reason, Set<Request> cut) {}

	/**
	 * @param edits to put back on the history
	 * @param after the world as it was before the undo
	 * @param partial the edits whose restore was interrupted, or {@code null}. Undoing those again must
	 *     keep {@code after} rather than capture a half-restored world.
	 */
	private record Redo(List<Edit> edits, String dimension, List<Snapshot> after, Set<Edit> partial) {}

	private static final class Holder {
		private static final UndoHistory SHARED = new UndoHistory(new MinecraftUndoWorld());
	}

	private final World world;
	/** Held across capture and dispatch, so history order matches the order edits reach the server. */
	private final ReentrantLock editing = new ReentrantLock();
	private final Deque<Edit> stack = new ArrayDeque<>();
	private int totalVoxels;
	private Floor floor;
	private Redo redo;
	/** Bumped on clear, so work started in one world is never recorded in the next. */
	private int epoch;

	UndoHistory(World world) {
		this.world = world;
	}

	public static UndoHistory shared() {
		return Holder.SHARED;
	}

	public static void register() {
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> shared().clear());
	}

	/** Attributes edits made on this thread to {@code request} while {@code run} executes. */
	static void runAs(Request request, Runnable run) {
		Request previous = CURRENT.get();
		CURRENT.set(request);
		try {
			run.run();
		} finally {
			CURRENT.set(previous);
		}
	}

	public synchronized void clear() {
		stack.clear();
		totalVoxels = 0;
		floor = null;
		redo = null;
		epoch++;
	}

	/** Whether Undo has something to act on, if only to say why it cannot go further back. */
	public synchronized boolean canUndo() {
		return !stack.isEmpty() || floor != null;
	}

	public synchronized boolean canRedo() {
		return redo != null;
	}

	synchronized int size() {
		return stack.size();
	}

	/**
	 * Snapshots {@code regions}, runs {@code send}, and records the edit.
	 *
	 * @param cannotUndo why this edit cannot be reverted, or {@code null} when {@code regions} covers it
	 */
	public Applied apply(
			String label,
			List<Box> regions,
			String cannotUndo,
			ToolContext context,
			Supplier<CommandDispatcher.DispatchResult> send
	) {
		if (cannotUndo == null && regions.isEmpty()) {
			return new Applied(send.get(), "");
		}
		if (!lockEditing(context)) {
			return new Applied(new CommandDispatcher.DispatchResult(0, 0, true, "Cancelled."), "");
		}
		try {
			int startEpoch;
			synchronized (this) {
				startEpoch = epoch;
			}
			Request request = CURRENT.get() != null ? CURRENT.get() : new Request(0);
			String dimension = world.dimension();
			Capture capture = cannotUndo != null ? Capture.failed(cannotUndo)
					: dimension == null ? Capture.failed("not in a world") : capture(regions, MAX_EDIT_VOXELS);
			CommandDispatcher.DispatchResult result;
			try {
				result = send.get();
			} finally {
				// Recorded even if sending failed part way, since some of it may have run.
				record(startEpoch, new Edit(request, label, dimension, List.copyOf(regions), capture.snapshots()),
						capture.failure());
			}
			String note = "";
			if (capture.failure() != null) {
				note = "No undo point for this edit (" + capture.failure() + "). The player's Undo cannot go back past it.";
			} else if (capture.snapshots().stream().anyMatch(Snapshot::hasBlockEntities)) {
				note = "The region held block entities; undo restores block states only, not container or sign contents.";
			}
			return new Applied(result, note);
		} finally {
			editing.unlock();
		}
	}

	/** Reverts the newest request's edits, newest first, stopping before anything unsafe. */
	public Outcome undo(ToolContext context) {
		if (!editing.tryLock()) {
			return Outcome.refused("A world edit or undo is still in progress.");
		}
		try {
			String dimension = world.dimension();
			if (dimension == null) {
				return Outcome.refused("Not connected to a world.");
			}
			List<Edit> targets = new ArrayList<>();
			String stopped = null;
			Redo previous;
			int startEpoch;
			synchronized (this) {
				startEpoch = epoch;
				previous = redo;
				if (stack.isEmpty()) {
					return Outcome.refused(floor == null ? "Nothing to undo." : "Can't undo further: " + floor.reason() + ".");
				}
				Request request = stack.peekLast().request();
				List<Edit> newerForeign = new ArrayList<>();
				for (Iterator<Edit> it = stack.descendingIterator(); it.hasNext() && stopped == null; ) {
					Edit edit = it.next();
					if (edit.request() != request) {
						newerForeign.add(edit);
					} else if (!edit.dimension().equals(dimension)) {
						stopped = "Go to " + edit.dimension() + " to undo " + (targets.isEmpty() ? "it" : "the rest") + ".";
					} else {
						Edit blocker = newerForeign.stream().filter(edit::overlaps).findFirst().orElse(null);
						if (blocker == null) {
							targets.add(edit);
						} else {
							stopped = "Stopped early: a newer request in tab " + blocker.request().tabId
									+ " changed some of the same blocks. Undo again to revert that one first.";
						}
					}
				}
			}
			if (targets.isEmpty()) {
				return Outcome.refused("Nothing undone. " + stopped);
			}

			List<Snapshot> after;
			if (previous != null && new HashSet<>(targets).equals(previous.partial())) {
				after = previous.after();
			} else {
				// Oldest first, matching the order Redo replays them.
				Set<Box> regions = new LinkedHashSet<>();
				targets.reversed().forEach(edit -> regions.addAll(edit.regions()));
				// The whole history is the limit here, since a request can hold many edits.
				Capture current = capture(List.copyOf(regions), MAX_TOTAL_VOXELS);
				if (current.failure() != null) {
					return Outcome.refused("Can't undo right now: " + current.failure() + ". Nothing was changed.");
				}
				after = current.snapshots();
			}

			List<String> commands = new ArrayList<>();
			for (Edit edit : targets) {
				edit.before().forEach(snapshot -> commands.addAll(compileRestoreCommands(snapshot)));
			}
			int sent = restore(commands, context, dimension);
			synchronized (this) {
				if (epoch != startEpoch) {
					return Outcome.refused("Undo stopped: you left the world.");
				}
				if (sent < commands.size()) {
					if (sent > 0) {
						redo = new Redo(List.of(), dimension, after, new HashSet<>(targets));
					}
					return new Outcome(false,
							"Undo was interrupted after " + sent + "/" + commands.size() + " commands, so the world is only "
									+ "partly reverted. Press Undo again to finish, or Redo to put it back.",
							sent > 0 ? "The player pressed Undo but it was interrupted, so your last changes are only partly "
									+ "reverted. Inspect the area before building on it." : null);
				}
				Request request = targets.getFirst().request();
				for (Edit edit : targets) {
					stack.removeLastOccurrence(edit);
					totalVoxels -= edit.voxels();
				}
				redo = new Redo(List.copyOf(targets.reversed()), dimension, after, null);

				StringBuilder message = new StringBuilder("Undid ")
						.append(count(targets.size())).append(" from the latest request (").append(labels(targets)).append(").");
				if (stopped != null) {
					message.append(' ').append(stopped);
				} else if (floor != null && floor.cut().contains(request)
						&& stack.stream().noneMatch(e -> e.request() == request)) {
					message.append(" Could not revert the rest of that request: ").append(floor.reason()).append('.');
				}
				if (targets.stream().flatMap(e -> e.before().stream()).anyMatch(Snapshot::hasBlockEntities)) {
					message.append(" Chest and sign contents were not saved.");
				}
				return new Outcome(true, message.toString(),
						"The player pressed Undo, which reverted your " + labels(targets) + " changes within " + bounds(targets)
								+ ". Those blocks are as they were before. Check the world before relying on earlier results.");
			}
		} finally {
			editing.unlock();
		}
	}

	/** Re-applies what the last undo reverted. Any new edit discards it. */
	public Outcome redo(ToolContext context) {
		if (!editing.tryLock()) {
			return Outcome.refused("A world edit or undo is still in progress.");
		}
		try {
			Redo pending;
			int startEpoch;
			synchronized (this) {
				pending = redo;
				startEpoch = epoch;
			}
			if (pending == null) {
				return Outcome.refused("Nothing to redo.");
			}
			if (!pending.dimension().equals(world.dimension())) {
				return Outcome.refused("Go to " + pending.dimension() + " to redo.");
			}
			// Only checks that the area is loaded, so the commands cannot silently miss.
			Capture loaded = capture(pending.after().stream().map(Snapshot::box).toList(), MAX_TOTAL_VOXELS);
			if (loaded.failure() != null) {
				return Outcome.refused("Can't redo right now: " + loaded.failure() + ". Nothing was changed.");
			}

			List<String> commands = new ArrayList<>();
			pending.after().forEach(snapshot -> commands.addAll(compileRestoreCommands(snapshot)));
			int sent = restore(commands, context, pending.dimension());
			synchronized (this) {
				if (epoch != startEpoch) {
					return Outcome.refused("Redo stopped: you left the world.");
				}
				boolean complete = sent == commands.size();
				if (sent > 0) {
					// Back on the history even when partial, so Undo can still revert what did run.
					pending.edits().forEach(this::push);
					Set<Edit> partial = pending.edits().isEmpty() ? pending.partial() : new HashSet<>(pending.edits());
					redo = complete ? null : new Redo(List.of(), pending.dimension(), pending.after(), partial);
				}
				if (!complete) {
					return new Outcome(false,
							"Redo was interrupted after " + sent + "/" + commands.size()
									+ " commands. Press Redo again to finish, or Undo to revert it.",
							sent > 0 ? "The player pressed Redo but it was interrupted. Inspect the area before building on it."
									: null);
				}
				return new Outcome(true, "Redid the last undo.",
						"The player pressed Redo, so the changes reverted by the last Undo are back in the world.");
			}
		} finally {
			editing.unlock();
		}
	}

	private boolean lockEditing(ToolContext context) {
		try {
			while (!editing.tryLock(100, TimeUnit.MILLISECONDS)) {
				if (context.isCancelled()) {
					return false;
				}
			}
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private Capture capture(List<Box> regions, int maxVoxels) {
		long total = 0;
		for (Box box : regions) {
			total += box.volume();
			if (total > maxVoxels) {
				return Capture.failed("it covers more than " + maxVoxels + " blocks");
			}
		}
		List<Box> slices = new ArrayList<>();
		regions.forEach(box -> box.slice(CAPTURE_SLICE_VOXELS, slices));

		List<Snapshot> snapshots = new ArrayList<>(slices.size());
		int from = 0;
		while (from < slices.size()) {
			int to = from;
			long voxels = 0;
			while (to < slices.size() && voxels + slices.get(to).volume() <= CAPTURE_SLICE_VOXELS) {
				voxels += slices.get(to++).volume();
			}
			Capture part = world.capture(slices.subList(from, to));
			if (part.failure() != null) {
				return part;
			}
			snapshots.addAll(part.snapshots());
			from = to;
		}
		return new Capture(snapshots, null);
	}

	/** Returns how many commands were sent. */
	private int restore(List<String> commands, ToolContext context, String dimension) {
		int sent = 0;
		while (sent < commands.size()) {
			List<String> batch = commands.subList(sent, Math.min(sent + RESTORE_BATCH, commands.size()));
			CommandDispatcher.DispatchResult result = world.send(List.copyOf(batch), context, dimension);
			sent += result.dispatched();
			if (result.cancelled()) {
				break;
			}
		}
		return sent;
	}

	private synchronized void record(int startEpoch, Edit edit, String failure) {
		if (startEpoch != epoch) {
			return;
		}
		redo = null;
		if (failure != null) {
			Set<Request> cut = cut();
			stack.forEach(e -> cut.add(e.request()));
			cut.add(edit.request());
			floor = new Floor(edit.label() + " could not be saved for undo (" + failure + ")", cut);
			stack.clear();
			totalVoxels = 0;
			return;
		}
		push(edit);
	}

	private synchronized void push(Edit edit) {
		stack.addLast(edit);
		totalVoxels += edit.voxels();
		while (stack.size() > MAX_EDITS || totalVoxels > MAX_TOTAL_VOXELS) {
			Edit evicted = stack.removeFirst();
			totalVoxels -= evicted.voxels();
			Set<Request> cut = cut();
			cut.add(evicted.request());
			floor = new Floor("older changes no longer fit in the undo history", cut);
		}
	}

	private Set<Request> cut() {
		return floor == null ? new HashSet<>() : new HashSet<>(floor.cut());
	}

	static List<String> compileRestoreCommands(Snapshot s) {
		List<String> commands = new ArrayList<>();
		Box box = s.box();
		int cursor = 0;
		for (int y = box.minY(); y <= box.maxY(); y++) {
			for (int z = box.minZ(); z <= box.maxZ(); z++) {
				int x = box.minX();
				while (x <= box.maxX()) {
					int pIdx = s.voxels()[cursor];
					String block = s.palette()[pIdx];
					int runStart = x;
					while (x + 1 <= box.maxX() && s.voxels()[cursor + 1] == pIdx) {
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

	private static String count(int edits) {
		return edits == 1 ? "1 change" : edits + " changes";
	}

	private static String labels(List<Edit> edits) {
		return String.join(", ", edits.reversed().stream().map(Edit::label).distinct().toList());
	}

	private static String bounds(List<Edit> edits) {
		Box all = null;
		for (Edit edit : edits) {
			for (Box b : edit.regions()) {
				all = all == null ? b : new Box(
						Math.min(all.minX(), b.minX()), Math.min(all.minY(), b.minY()), Math.min(all.minZ(), b.minZ()),
						Math.max(all.maxX(), b.maxX()), Math.max(all.maxY(), b.maxY()), Math.max(all.maxZ(), b.maxZ()));
			}
		}
		return "(" + all.minX() + " " + all.minY() + " " + all.minZ() + ") to ("
				+ all.maxX() + " " + all.maxY() + " " + all.maxZ() + ")";
	}
}
