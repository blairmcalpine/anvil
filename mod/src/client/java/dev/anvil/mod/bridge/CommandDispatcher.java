package dev.anvil.mod.bridge;

import dev.anvil.core.tool.ToolContext;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.Minecraft;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Client-ticked, rate-limited command queue that replaces synchronous single-tick bursts.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Adaptive throughput: faster in singleplayer, conservative on remote multiplayer servers.</li>
 *   <li>Atomic command groups: paired multi-block commands (e.g. door lower+upper) stay in one tick.</li>
 *   <li>Blocking-future tool contract with cancellation polling on the background agent thread.</li>
 *   <li>Disconnect safety: queued commands are cleared and pending futures cancelled on disconnect.</li>
 * </ul>
 */
public final class CommandDispatcher {

	static final int SINGLEPLAYER_COMMANDS_PER_TICK = 16;
	static final int MULTIPLAYER_COMMANDS_PER_TICK = 3;
	private static final long CANCEL_POLL_MS = 100;
	private static final long MAX_WAIT_SECONDS = 60;

	private static final Object LOCK = new Object();
	private static final Deque<QueuedBatch> QUEUE = new ArrayDeque<>();

	private CommandDispatcher() {}

	public static void register() {
		ClientTickEvents.END_CLIENT_TICK.register(CommandDispatcher::onEndTick);
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> clearAll("Disconnected from world."));
	}

	public static DispatchResult dispatchAndAwait(List<String> commands, ToolContext context) {
		return dispatchAndAwait(commands, context, null);
	}

	/** @param dimension where the commands belong, or {@code null} for wherever the first one is sent */
	static DispatchResult dispatchAndAwait(List<String> commands, ToolContext context, String dimension) {
		Objects.requireNonNull(commands, "commands must not be null");
		List<List<String>> singletonGroups = new ArrayList<>(commands.size());
		for (String cmd : commands) {
			singletonGroups.add(List.of(cmd));
		}
		return dispatchGroupsAndAwait(singletonGroups, context, dimension);
	}

	public static DispatchResult dispatchGroupsAndAwait(List<List<String>> groups, ToolContext context) {
		return dispatchGroupsAndAwait(groups, context, null);
	}

	private static DispatchResult dispatchGroupsAndAwait(
			List<List<String>> groups, ToolContext context, String dimension) {
		Objects.requireNonNull(groups, "groups must not be null");
		List<List<String>> nonEmptyGroups = new ArrayList<>();
		int total = 0;
		for (List<String> group : groups) {
			if (group != null && !group.isEmpty()) {
				nonEmptyGroups.add(List.copyOf(group));
				total += group.size();
			}
		}
		if (total == 0) {
			return new DispatchResult(0, 0, false, "");
		}

		QueuedBatch batch = new QueuedBatch(nonEmptyGroups, total, context, dimension);
		synchronized (LOCK) {
			QUEUE.addLast(batch);
		}

		long deadlineNs = System.nanoTime() + MAX_WAIT_SECONDS * 1_000_000_000L;
		while (true) {
			if (context != null && context.isCancelled()) {
				batch.cancel("Cancelled.");
				return new DispatchResult(batch.dispatched, batch.total, true, "Cancelled.");
			}
			if (System.nanoTime() >= deadlineNs) {
				batch.cancel("Timed out waiting for command dispatcher.");
				return new DispatchResult(batch.dispatched, batch.total, true, "Timed out waiting for command dispatcher.");
			}
			try {
				return batch.future.get(CANCEL_POLL_MS, TimeUnit.MILLISECONDS);
			} catch (TimeoutException ignored) {
				// Keep polling until the client tick thread finishes dispatching or cancel is requested.
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				batch.cancel("Interrupted.");
				return new DispatchResult(batch.dispatched, batch.total, true, "Interrupted.");
			} catch (ExecutionException e) {
				Throwable cause = e.getCause();
				String msg = cause != null && cause.getMessage() != null ? cause.getMessage() : "Command dispatch failed";
				return new DispatchResult(batch.dispatched, batch.total, true, msg);
			}
		}
	}

	public static void clearAll(String reason) {
		List<QueuedBatch> drained;
		synchronized (LOCK) {
			drained = new ArrayList<>(QUEUE);
			QUEUE.clear();
		}
		for (QueuedBatch batch : drained) {
			batch.cancel(reason);
		}
	}

	static int drainGroupsForBudget(Deque<List<String>> pendingGroups, int budget, List<String> out) {
		int used = 0;
		while (!pendingGroups.isEmpty()) {
			List<String> next = pendingGroups.peekFirst();
			// Always allow the first group through even if it exceeds budget so nothing deadlocks.
			if (used > 0 && used + next.size() > budget) {
				break;
			}
			pendingGroups.removeFirst();
			out.addAll(next);
			used += next.size();
		}
		return used;
	}

	private static void onEndTick(Minecraft client) {
		if (client.player == null || client.player.connection == null || client.level == null) {
			return;
		}
		String dimension = client.level.dimension().identifier().toString();
		int budget = client.hasSingleplayerServer()
				? SINGLEPLAYER_COMMANDS_PER_TICK
				: MULTIPLAYER_COMMANDS_PER_TICK;

		int remaining = budget;
		while (remaining > 0) {
			QueuedBatch current;
			List<String> toSend = new ArrayList<>();
			boolean done;
			synchronized (LOCK) {
				current = QUEUE.peekFirst();
				if (current == null) {
					return;
				}
				if (current.isCancelled()) {
					QUEUE.pollFirst();
					current.completeCancelled();
					continue;
				}
				if (!current.belongsIn(dimension)) {
					QUEUE.pollFirst();
					current.cancelled = true;
					current.cancelReason = "The player changed dimension, so the remaining commands were not sent.";
					current.completeCancelled();
					continue;
				}
				int used = drainGroupsForBudget(current.pendingGroups, remaining, toSend);
				remaining -= used;
				done = current.pendingGroups.isEmpty();
				if (done) {
					QUEUE.pollFirst();
				}
			}

			for (String cmd : toSend) {
				client.player.connection.sendCommand(cmd);
				current.dispatched++;
			}

			if (done) {
				current.future.complete(new DispatchResult(current.dispatched, current.total, false, ""));
			} else {
				break;
			}
		}
	}

	public record DispatchResult(int dispatched, int total, boolean cancelled, String message) {}

	private static final class QueuedBatch {
		final Deque<List<String>> pendingGroups;
		final int total;
		final ToolContext context;
		final CompletableFuture<DispatchResult> future = new CompletableFuture<>();
		volatile int dispatched;
		volatile boolean cancelled;
		volatile String cancelReason = "";
		/** Coordinates mean something else in another dimension, so the batch never follows the player there. */
		private String dimension;

		QueuedBatch(List<List<String>> groups, int total, ToolContext context, String dimension) {
			this.pendingGroups = new ArrayDeque<>(groups);
			this.total = total;
			this.context = context;
			this.dimension = dimension;
		}

		boolean belongsIn(String current) {
			if (dimension == null) {
				dimension = current;
			}
			return dimension.equals(current);
		}

		boolean isCancelled() {
			return cancelled || (context != null && context.isCancelled());
		}

		void cancel(String reason) {
			this.cancelled = true;
			this.cancelReason = reason == null ? "Cancelled." : reason;
			synchronized (LOCK) {
				QUEUE.remove(this);
			}
			completeCancelled();
		}

		void completeCancelled() {
			future.complete(new DispatchResult(dispatched, total, true, cancelReason));
		}
	}
}
