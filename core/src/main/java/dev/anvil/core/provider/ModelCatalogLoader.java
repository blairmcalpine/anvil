package dev.anvil.core.provider;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Loads model lists in the background for a screen that polls {@link #state()} each frame. Only the
 * newest request can change the state, so a slow answer for a provider the player left is ignored.
 * Lists are cached in memory per provider, address, and key.
 */
public final class ModelCatalogLoader {

	/** A whole list, all its pages included. */
	private static final long DEADLINE_SECONDS = 45;

	public enum Status {
		IDLE,
		LOADING,
		LOADED,
		FAILED
	}

	/** @param error plain language, set when {@code status} is {@link Status#FAILED} */
	public record State(Status status, List<ModelInfo> models, String error) {
		private static final State IDLE = new State(Status.IDLE, List.of(), "");
		private static final State LOADING = new State(Status.LOADING, List.of(), "");

		private static State loaded(List<ModelInfo> models) {
			return new State(Status.LOADED, List.copyOf(models), "");
		}

		private static State failed(String error) {
			return new State(Status.FAILED, List.of(), error);
		}
	}

	private final Map<String, List<ModelInfo>> cache = new HashMap<>();
	private final Executor executor;
	private final long deadlineMs;
	private State state = State.IDLE;
	/** The cancel flag of the newest request, which also identifies it. */
	private AtomicBoolean current;

	public ModelCatalogLoader() {
		this(task -> Thread.ofVirtual().name("anvil-model-list").start(task), DEADLINE_SECONDS * 1_000);
	}

	ModelCatalogLoader(Executor executor, long deadlineMs) {
		this.executor = executor;
		this.deadlineMs = deadlineMs;
	}

	public synchronized State state() {
		return state;
	}

	/** @param refresh ask the provider again even if this list is cached */
	public synchronized void load(ProviderConfig config, boolean refresh) {
		cancel();
		String key = cacheKey(config);
		List<ModelInfo> cached = cache.get(key);
		if (cached != null && !refresh) {
			state = State.loaded(cached);
			return;
		}
		AtomicBoolean cancelled = new AtomicBoolean(false);
		current = cancelled;
		state = State.LOADING;
		executor.execute(() -> fetch(config, key, cancelled));
	}

	/** Stops any request and forgets its answer. */
	public synchronized void cancel() {
		if (current != null) {
			current.set(true);
			current = null;
		}
		state = State.IDLE;
	}

	private void fetch(ProviderConfig config, String key, AtomicBoolean cancelled) {
		AtomicBoolean timedOut = new AtomicBoolean(false);
		CompletableFuture<Void> deadline = CompletableFuture.runAsync(() -> {
			timedOut.set(true);
			cancelled.set(true);
		}, CompletableFuture.delayedExecutor(deadlineMs, TimeUnit.MILLISECONDS));
		List<ModelInfo> models = null;
		String error = "";
		try {
			models = ModelCatalog.fetch(config, cancelled);
		} catch (Exception e) {
			if (e instanceof InterruptedException) {
				Thread.currentThread().interrupt();
			}
			if (timedOut.get()) {
				error = "The model list took too long to load.";
			} else if (e instanceof IllegalArgumentException) {
				// The HTTP client refusing the address or a header; its own message can quote the key.
				error = "Check the base URL and API key.";
			} else {
				error = ErrorClassifier.fromThrowable(e, ModelCatalog.label(config.type()), config.apiKey())
						.userMessage();
			}
		} finally {
			deadline.cancel(false);
		}
		synchronized (this) {
			if (current != cancelled) {
				return;
			}
			current = null;
			if (models == null) {
				state = State.failed(error);
			} else {
				cache.put(key, List.copyOf(models));
				state = State.loaded(models);
			}
		}
	}

	/** Hashed, so the key is not held anywhere it does not need to be. */
	private static String cacheKey(ProviderConfig config) {
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256")
					.digest(config.apiKey().getBytes(StandardCharsets.UTF_8));
			return config.endpoint() + "|" + HexFormat.of().formatHex(hash);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required by the Java platform", e);
		}
	}
}
