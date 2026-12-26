package dev.anvil.core.provider;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

import dev.anvil.core.message.ContentBlock;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Shared HTTP execution, cancellation polling, error formatting, and safe JSON helpers
 * for LLM provider adapters.
 */
final class ProviderHttpHelper {

	static final int DEFAULT_CONNECT_TIMEOUT_SECONDS = 15;
	static final int MAX_ERROR_BODY_CHARS = 500;
	private static final long CANCEL_POLL_MS = 100;

	private ProviderHttpHelper() {}

	static HttpClient defaultClient() {
		return HttpClient.newBuilder()
				.connectTimeout(Duration.ofSeconds(DEFAULT_CONNECT_TIMEOUT_SECONDS))
				.build();
	}

	static HttpResponse<String> send(
			HttpClient client,
			HttpRequest request,
			AtomicBoolean cancelled,
			String providerLabel
	) throws IOException, InterruptedException {
		if (cancelled != null && cancelled.get()) {
			throw new CancellationException(providerLabel + " request cancelled before sending");
		}

		CompletableFuture<HttpResponse<String>> future =
				client.sendAsync(request, HttpResponse.BodyHandlers.ofString());

		while (true) {
			if (cancelled != null && cancelled.get()) {
				future.cancel(true);
				throw new CancellationException(providerLabel + " request cancelled");
			}
			try {
				return future.get(CANCEL_POLL_MS, TimeUnit.MILLISECONDS);
			} catch (InterruptedException e) {
				future.cancel(true);
				throw e;
			} catch (TimeoutException ignored) {
				// Keep polling until the response arrives or cancellation is requested.
			} catch (CancellationException e) {
				throw new CancellationException(providerLabel + " request cancelled");
			} catch (ExecutionException e) {
				Throwable cause = e.getCause();
				if (cause instanceof IOException io) {
					throw io;
				}
				if (cause instanceof InterruptedException ie) {
					Thread.currentThread().interrupt();
					throw ie;
				}
				if (cause instanceof RuntimeException re) {
					throw re;
				}
				throw new IOException(providerLabel + " HTTP failure: " + cause.getMessage(), cause);
			}
		}
	}

	static void ensureSuccess(HttpResponse<String> response, String providerLabel, String apiKey) {
		int status = response.statusCode();
		if (status < 200 || status >= 300) {
			throw ErrorClassifier.fromHttpResponse(response, providerLabel, apiKey);
		}
	}

	/**
	 * Builds a call from the model's raw argument text. Bad JSON is the model's mistake, so it is kept on
	 * the call for the loop to report back, rather than thrown: an exception would end the turn, and its
	 * text could be mistaken for a transient error.
	 */
	static ContentBlock.ToolCall toolCall(String id, String name, String rawArgs, String thoughtSignature) {
		if (rawArgs == null || rawArgs.isBlank()) {
			return new ContentBlock.ToolCall(id, name, new JsonObject(), thoughtSignature);
		}
		try {
			JsonElement parsed = JsonParser.parseString(rawArgs);
			if (parsed.isJsonObject()) {
				return new ContentBlock.ToolCall(id, name, parsed.getAsJsonObject(), thoughtSignature);
			}
			// Some models encode the object twice.
			if (parsed.isJsonPrimitive() && parsed.getAsJsonPrimitive().isString()) {
				JsonElement inner = JsonParser.parseString(parsed.getAsString());
				if (inner.isJsonObject()) {
					return new ContentBlock.ToolCall(id, name, inner.getAsJsonObject(), thoughtSignature);
				}
			}
		} catch (JsonSyntaxException e) {
			// Reported below.
		}
		return new ContentBlock.ToolCall(
				id, name, new JsonObject(), thoughtSignature, "not a valid JSON object: " + truncateBody(rawArgs));
	}

	/**
	 * Executes an HTTP request and invokes {@code onDataLine} for every SSE {@code data: ...} payload.
	 * Non-2xx responses are buffered and routed through {@link ErrorClassifier#fromHttpResponse} so
	 * retries, {@code Retry-After}, Gemini {@code RetryInfo}, and secret redaction work identically.
	 */
	static boolean streamSse(
			HttpClient client,
			HttpRequest request,
			AtomicBoolean cancelled,
			String providerLabel,
			String apiKey,
			Consumer<String> onDataLine
	) throws IOException, InterruptedException {
		Duration idle = request.timeout().orElse(Duration.ofSeconds(ProviderConfig.DEFAULT_TIMEOUT_SECONDS));
		return streamSse(client, request, cancelled, providerLabel, apiKey, onDataLine, idle.toMillis());
	}

	/**
	 * @param idleTimeoutMs how long the body may go without a line before the stream counts as stalled.
	 *     {@link HttpRequest#timeout} only covers the wait for headers, so without this a provider that
	 *     stops sending mid-stream would hang the run until the player presses Stop.
	 * @return whether the stream ended with the {@code [DONE]} marker some providers send
	 */
	static boolean streamSse(
			HttpClient client,
			HttpRequest request,
			AtomicBoolean cancelled,
			String providerLabel,
			String apiKey,
			Consumer<String> onDataLine,
			long idleTimeoutMs
	) throws IOException, InterruptedException {
		if (cancelled != null && cancelled.get()) {
			throw new CancellationException(providerLabel + " request cancelled before sending");
		}
		CompletableFuture<HttpResponse<InputStream>> future =
				client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
		HttpResponse<InputStream> response;
		while (true) {
			if (cancelled != null && cancelled.get()) {
				future.cancel(true);
				throw new CancellationException(providerLabel + " request cancelled");
			}
			try {
				response = future.get(CANCEL_POLL_MS, TimeUnit.MILLISECONDS);
				break;
			} catch (InterruptedException e) {
				future.cancel(true);
				throw e;
			} catch (TimeoutException ignored) {
				// Keep polling until headers arrive or cancellation is requested.
			} catch (CancellationException e) {
				throw new CancellationException(providerLabel + " request cancelled");
			} catch (ExecutionException e) {
				Throwable cause = e.getCause();
				if (cause instanceof IOException io) {
					throw io;
				}
				if (cause instanceof InterruptedException ie) {
					Thread.currentThread().interrupt();
					throw ie;
				}
				if (cause instanceof RuntimeException re) {
					throw re;
				}
				throw new IOException(providerLabel + " HTTP failure: " + cause.getMessage(), cause);
			}
		}

		InputStream stream = response.body();
		AtomicBoolean done = new AtomicBoolean(false);
		AtomicBoolean watcherCancelled = new AtomicBoolean(false);
		AtomicBoolean stalled = new AtomicBoolean(false);
		AtomicLong lastLineNs = new AtomicLong(System.nanoTime());
		long idleNs = Math.max(1, idleTimeoutMs) * 1_000_000L;
		Thread watcher = Thread.ofVirtual().name(providerLabel + "-sse-watch").start(() -> {
			while (!done.get()) {
				boolean cancel = cancelled != null && cancelled.get();
				boolean idle = System.nanoTime() - lastLineNs.get() > idleNs;
				if (cancel || idle) {
					(cancel ? watcherCancelled : stalled).set(true);
					try {
						stream.close();
					} catch (IOException ignored) {
						// Closing unblocks reader.readLine().
					}
					return;
				}
				try {
					Thread.sleep(CANCEL_POLL_MS);
				} catch (InterruptedException e) {
					return;
				}
			}
		});

		int status = response.statusCode();
		boolean failed = status < 200 || status >= 300;
		String errorBody = "";
		boolean sawDone = false;
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
			if (failed) {
				errorBody = new String(stream.readNBytes(MAX_ERROR_BODY_CHARS * 4), StandardCharsets.UTF_8);
			} else {
				String line;
				while ((line = reader.readLine()) != null) {
					lastLineNs.set(System.nanoTime());
					if (cancelled != null && cancelled.get()) {
						throw new CancellationException(providerLabel + " stream cancelled");
					}
					if (line.startsWith("data:")) {
						String payload = line.substring(5).trim();
						if ("[DONE]".equals(payload)) {
							sawDone = true;
						} else if (!payload.isEmpty()) {
							onDataLine.accept(payload);
						}
					}
				}
			}
		} catch (IOException e) {
			if (!watcherCancelled.get() && !stalled.get()) {
				throw e;
			}
		} finally {
			done.set(true);
			watcher.interrupt();
		}
		if (watcherCancelled.get()) {
			throw new CancellationException(providerLabel + " stream cancelled");
		}
		if (stalled.get()) {
			throw new HttpTimeoutException(
					providerLabel + " stream stalled: no data for " + Math.max(1, idleTimeoutMs / 1000) + "s");
		}
		if (failed) {
			throw ErrorClassifier.fromHttpResponse(new StringBodyResponse(response, errorBody), providerLabel, apiKey);
		}
		return sawDone;
	}

	private record StringBodyResponse(HttpResponse<InputStream> delegate, String body)
			implements HttpResponse<String> {
		@Override
		public int statusCode() {
			return delegate.statusCode();
		}

		@Override
		public HttpRequest request() {
			return delegate.request();
		}

		@Override
		public java.util.Optional<HttpResponse<String>> previousResponse() {
			return java.util.Optional.empty();
		}

		@Override
		public java.net.http.HttpHeaders headers() {
			return delegate.headers();
		}

		@Override
		public java.util.Optional<javax.net.ssl.SSLSession> sslSession() {
			return delegate.sslSession();
		}

		@Override
		public java.net.URI uri() {
			return delegate.uri();
		}

		@Override
		public HttpClient.Version version() {
			return delegate.version();
		}
	}

	/**
	 * Whether a request failed because of its thinking settings or replayed thinking blocks. The adapter
	 * then sends it once more without either: losing visible reasoning beats failing the run.
	 */
	static boolean isThinkingRejected(ProviderException e) {
		String body = e.redactedBody().toLowerCase(Locale.ROOT);
		return e.kind() == ProviderException.ErrorKind.BAD_REQUEST
				&& (body.contains("thinking") || body.contains("thoughts") || body.contains("reasoning")
						|| body.contains("encrypted_content")
						|| body.contains("bound to a different conversation"));
	}

	/** Whether a request failed because of its effort setting, which not every server words as "reasoning". */
	static boolean isEffortRejected(ProviderException e) {
		return e.kind() == ProviderException.ErrorKind.BAD_REQUEST
				&& e.redactedBody().toLowerCase(Locale.ROOT).contains("effort");
	}

	static String truncateBody(String body) {
		if (body == null || body.isBlank()) {
			return "<empty body>";
		}
		String trimmed = body.trim();
		if (trimmed.length() <= MAX_ERROR_BODY_CHARS) {
			return trimmed;
		}
		return trimmed.substring(0, MAX_ERROR_BODY_CHARS) + "... [truncated]";
	}

	static JsonObject parseJsonObject(String rawJson, String providerLabel) {
		try {
			JsonElement parsed = JsonParser.parseString(rawJson);
			if (!parsed.isJsonObject()) {
				throw new IllegalStateException(providerLabel + " returned non-object JSON: " + truncateBody(rawJson));
			}
			return parsed.getAsJsonObject();
		} catch (JsonSyntaxException e) {
			throw new IllegalStateException(
					providerLabel + " returned invalid JSON: " + truncateBody(rawJson),
					e
			);
		}
	}

	static String optionalString(JsonObject obj, String key, String fallback) {
		if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
			return fallback;
		}
		JsonElement elem = obj.get(key);
		return elem.isJsonPrimitive() ? elem.getAsString() : fallback;
	}

	static JsonObject optionalObject(JsonObject obj, String key) {
		return obj != null && obj.has(key) && obj.get(key).isJsonObject() ? obj.getAsJsonObject(key) : new JsonObject();
	}

	static JsonArray optionalArray(JsonObject obj, String key) {
		return obj != null && obj.has(key) && obj.get(key).isJsonArray() ? obj.getAsJsonArray(key) : new JsonArray();
	}

	static int optionalInt(JsonObject obj, String key, int fallback) {
		if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
			return fallback;
		}
		JsonElement elem = obj.get(key);
		if (!elem.isJsonPrimitive()) {
			return fallback;
		}
		try {
			return elem.getAsInt();
		} catch (NumberFormatException | UnsupportedOperationException e) {
			return fallback;
		}
	}
}
