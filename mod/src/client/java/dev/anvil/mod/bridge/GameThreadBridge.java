package dev.anvil.mod.bridge;

import net.minecraft.client.Minecraft;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Safely bridges background agent-loop threads to the Minecraft client tick thread.
 *
 * <p>Rule:
 * <ul>
 *   <li>HTTP calls to LLM providers ALWAYS run on a background thread.</li>
 *   <li>Reads/writes to Minecraft world or player state ALWAYS run through this bridge.</li>
 * </ul>
 */
public final class GameThreadBridge {

	private static final long DEFAULT_TIMEOUT_SECONDS = 5;

	private GameThreadBridge() {}

	public static <T> T call(Function<Minecraft, T> action) {
		return call(action, DEFAULT_TIMEOUT_SECONDS);
	}

	public static <T> T call(Function<Minecraft, T> action, long timeoutSeconds) {
		Objects.requireNonNull(action, "action must not be null");
		if (timeoutSeconds <= 0) {
			throw new IllegalArgumentException("timeoutSeconds must be positive: " + timeoutSeconds);
		}

		Minecraft client = Minecraft.getInstance();
		if (client.isSameThread()) {
			return action.apply(client);
		}

		CompletableFuture<T> future = new CompletableFuture<>();
		client.execute(() -> {
			try {
				future.complete(action.apply(client));
			} catch (Throwable t) {
				future.completeExceptionally(t);
			}
		});

		try {
			return future.get(timeoutSeconds, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while waiting for Minecraft client thread", e);
		} catch (TimeoutException e) {
			future.cancel(false);
			throw new IllegalStateException(
					"Timed out after " + timeoutSeconds + "s waiting for Minecraft client thread",
					e
			);
		} catch (ExecutionException e) {
			Throwable cause = e.getCause();
			if (cause instanceof RuntimeException re) {
				throw re;
			}
			throw new IllegalStateException(
					"Error executing action on Minecraft client thread: " + cause.getMessage(),
					cause
			);
		}
	}
}
