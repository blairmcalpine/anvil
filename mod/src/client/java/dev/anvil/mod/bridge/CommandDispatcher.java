package dev.anvil.mod.bridge;

import dev.anvil.core.tool.ToolContext;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Client-ticked, rate-limited command queue that replaces synchronous single-tick bursts.
 *
 * <p>In singleplayer the commands run directly on the integrated server as the player, and their feedback is
 * captured instead of shown. On a remote server they are sent over the connection, and system messages
 * arriving while the batch runs are captured and hidden on a best-effort basis.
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
	/** How long a cancelled batch waits for commands already handed to the server thread. */
	private static final long IN_FLIGHT_GRACE_SECONDS = 5;

	private static final Object LOCK = new Object();
	private static final Deque<QueuedBatch> QUEUE = new ArrayDeque<>();

	private CommandDispatcher() {}

	public static void register() {
		ClientTickEvents.END_CLIENT_TICK.register(CommandDispatcher::onEndTick);
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> clearAll("Disconnected from world."));
		ClientReceiveMessageEvents.ALLOW_GAME.register(
				(message, overlay) -> !captureFeedback(message.getString(), overlay));
	}

	/** Only the batch at the head of the queue listens, so two batches never share replies. */
	private static boolean captureFeedback(String text, boolean overlay) {
		QueuedBatch current;
		synchronized (LOCK) {
			current = QUEUE.peekFirst();
		}
		return current != null && current.capture != null
				&& current.capture.offer(text, overlay, System.nanoTime());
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
				return batch.cancelAndAwait("Cancelled.");
			}
			if (System.nanoTime() >= deadlineNs) {
				return batch.cancelAndAwait("Timed out waiting for command dispatcher.");
			}
			try {
				return batch.future.get(CANCEL_POLL_MS, TimeUnit.MILLISECONDS);
			} catch (TimeoutException ignored) {
				// Keep polling until the game threads finish dispatching or cancel is requested.
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return batch.cancelAndAwait("Interrupted.");
			} catch (ExecutionException e) {
				Throwable cause = e.getCause();
				String msg = cause != null && cause.getMessage() != null ? cause.getMessage() : "Command dispatch failed";
				return batch.result(true, msg);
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
			batch.markCancelled(reason);
			batch.completeCancelled();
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
		MinecraftServer server = client.getSingleplayerServer();
		int budget = server != null
				? SINGLEPLAYER_COMMANDS_PER_TICK
				: MULTIPLAYER_COMMANDS_PER_TICK;

		while (true) {
			QueuedBatch current;
			List<String> toSend = new ArrayList<>();
			synchronized (LOCK) {
				current = QUEUE.peekFirst();
				if (current == null || current.inFlight) {
					return;
				}
				if (current.isCancelled()) {
					QUEUE.pollFirst();
					current.completeCancelled();
					continue;
				}
				if (!current.belongsIn(dimension)) {
					QUEUE.pollFirst();
					current.markDimensionChanged();
					current.completeCancelled();
					continue;
				}
				if (current.pendingGroups.isEmpty()) {
					// Fully sent to a remote server and still listening for replies.
					if (!current.capture.isSettled(System.nanoTime())) {
						return;
					}
					QUEUE.pollFirst();
					current.future.complete(current.result(false, ""));
					continue;
				}
				drainGroupsForBudget(current.pendingGroups, budget, toSend);
				// Either way the batch stays queued, so batches never overlap.
				if (server != null) {
					current.inFlight = true;
				} else if (current.capture == null) {
					current.capture = new RemoteFeedbackCapture();
				}
			}

			if (server != null) {
				UUID playerId = client.player.getUUID();
				// A stopped server would run the task right here on the client thread.
				if (server.isStopped()) {
					clearAll("The integrated server stopped.");
				} else {
					server.execute(() -> runOnServer(server, playerId, current, toSend));
				}
				return;
			}

			current.remote = true;
			for (String cmd : toSend) {
				client.player.connection.sendCommand(cmd);
				current.capture.sent(System.nanoTime());
				current.dispatched++;
			}
			return;
		}
	}

	private static void runOnServer(MinecraftServer server, UUID playerId, QueuedBatch batch, List<String> commands) {
		try {
			if (batch.isCancelled()) {
				return;
			}
			ServerPlayer player = server.getPlayerList().getPlayer(playerId);
			if (player == null) {
				batch.markCancelled("The player is not on the integrated server.");
				return;
			}
			if (!batch.belongsIn(player.level().dimension().identifier().toString())) {
				batch.markDimensionChanged();
				return;
			}
			for (String command : commands) {
				batch.outcomes.add(execute(server, player, command));
				batch.dispatched++;
			}
		} catch (RuntimeException e) {
			batch.markCancelled("Command dispatch failed: " + e.getMessage());
		} finally {
			synchronized (LOCK) {
				batch.inFlight = false;
				if (batch.isCancelled()) {
					QUEUE.remove(batch);
					batch.completeCancelled();
				} else if (batch.pendingGroups.isEmpty()) {
					QUEUE.remove(batch);
					batch.future.complete(batch.result(false, ""));
				}
			}
		}
	}

	/** Runs as the player, but with feedback going to the result instead of chat or the admin log. */
	private static CommandOutput.Entry execute(MinecraftServer server, ServerPlayer player, String command) {
		List<String> lines = new ArrayList<>();
		boolean[] succeeded = {false};
		CommandSource capture = new CommandSource() {
			@Override
			public void sendSystemMessage(Component message) {
				lines.add(message.getString());
			}

			@Override
			public boolean acceptsSuccess() {
				return true;
			}

			@Override
			public boolean acceptsFailure() {
				return true;
			}

			@Override
			public boolean shouldInformAdmins() {
				return false;
			}
		};
		CommandSourceStack source = player.createCommandSourceStack()
				.withSource(capture)
				// Called once per fork of /execute, and never if the command does not parse.
				.withCallback((success, value) -> succeeded[0] |= success);
		server.getCommands().performPrefixedCommand(source, command);
		return new CommandOutput.Entry(command, succeeded[0], List.copyOf(lines));
	}

	public record DispatchResult(int dispatched, int total, boolean cancelled, String message, CommandOutput output) {
		public DispatchResult(int dispatched, int total, boolean cancelled, String message) {
			this(dispatched, total, cancelled, message, CommandOutput.NONE);
		}
	}

	private static final class QueuedBatch {
		final Deque<List<String>> pendingGroups;
		final int total;
		final ToolContext context;
		final CompletableFuture<DispatchResult> future = new CompletableFuture<>();
		final List<CommandOutput.Entry> outcomes = Collections.synchronizedList(new ArrayList<>());
		volatile int dispatched;
		volatile boolean remote;
		/** Set for remote batches once they start sending. */
		volatile RemoteFeedbackCapture capture;
		volatile boolean cancelled;
		volatile String cancelReason = "";
		/** Guarded by {@code LOCK}: the server thread still has commands of this batch to run. */
		boolean inFlight;
		/** Coordinates mean something else in another dimension, so the batch never follows the player there. */
		private String dimension;

		QueuedBatch(List<List<String>> groups, int total, ToolContext context, String dimension) {
			this.pendingGroups = new ArrayDeque<>(groups);
			this.total = total;
			this.context = context;
			this.dimension = dimension;
		}

		synchronized boolean belongsIn(String current) {
			if (dimension == null) {
				dimension = current;
			}
			return dimension.equals(current);
		}

		boolean isCancelled() {
			return cancelled || (context != null && context.isCancelled());
		}

		void markCancelled(String reason) {
			this.cancelReason = reason == null ? "Cancelled." : reason;
			this.cancelled = true;
		}

		void markDimensionChanged() {
			markCancelled("The player changed dimension, so the remaining commands were not sent.");
		}

		/** Waits for commands already on the server thread, so the counts include them. */
		DispatchResult cancelAndAwait(String reason) {
			synchronized (LOCK) {
				markCancelled(reason);
				if (!inFlight) {
					QUEUE.remove(this);
					completeCancelled();
				}
			}
			try {
				return future.get(IN_FLIGHT_GRACE_SECONDS, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} catch (ExecutionException | TimeoutException ignored) {
				// Report what has run so far.
			}
			return result(true, reason);
		}

		DispatchResult result(boolean wasCancelled, String message) {
			RemoteFeedbackCapture listening = capture;
			return new DispatchResult(dispatched, total, wasCancelled, message, new CommandOutput(remote,
					List.copyOf(outcomes), listening == null ? CommandOutput.Feedback.NONE : listening.close()));
		}

		void completeCancelled() {
			// A remote batch that is only waiting for replies has nothing left to cancel.
			boolean allSent = remote && dispatched == total;
			future.complete(allSent ? result(false, "") : result(true, cancelReason));
		}
	}
}
