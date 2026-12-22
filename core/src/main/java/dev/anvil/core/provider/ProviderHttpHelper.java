package dev.anvil.core.provider;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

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

	static void ensureSuccess(HttpResponse<String> response, String providerLabel) {
		ensureSuccess(response, providerLabel, "");
	}

	static void ensureSuccess(HttpResponse<String> response, String providerLabel, String apiKey) {
		int status = response.statusCode();
		if (status < 200 || status >= 300) {
			throw ErrorClassifier.fromHttpResponse(response, providerLabel, apiKey);
		}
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
