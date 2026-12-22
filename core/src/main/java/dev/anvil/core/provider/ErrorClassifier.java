package dev.anvil.core.provider;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classifies HTTP responses and runtime exceptions into {@link ProviderException.ErrorKind}
 * using patterns borrowed from pi-mono and opencode.
 *
 * <p>Key invariant: HTTP {@code 429} is never classified as {@code CONTEXT_OVERFLOW}
 * (avoiding pi-mono #1038 where rate limits triggered compaction instead of retry).
 */
public final class ErrorClassifier {

	private static final Pattern CONTEXT_OVERFLOW_PATTERN = Pattern.compile(
			"context.?length|maximum context|token limit|too many tokens|prompt is too long|"
					+ "input token count exceeds|request payload size exceeds",
			Pattern.CASE_INSENSITIVE
	);

	private static final Pattern HARD_QUOTA_PATTERN = Pattern.compile(
			"insufficient_quota|billing|quota exceeded.*day|daily.*quota|free_tier.*limit.*0|"
					+ "limit: 0|exceeded your current quota|plan and billing",
			Pattern.CASE_INSENSITIVE
	);

	private static final Pattern TRANSIENT_MESSAGE_PATTERN = Pattern.compile(
			"rate.?limit|too many requests|overloaded|service unavailable|resource.?exhausted|"
					+ "temporarily unavailable|try again|internal error|server error|timeout|timed out|"
					+ "connection reset|connection refused|socket|econnreset|eai_again",
			Pattern.CASE_INSENSITIVE
	);

	private static final Pattern RETRY_DELAY_SECONDS_PATTERN = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)s$");

	private ErrorClassifier() {}

	public static ProviderException fromHttpResponse(
			HttpResponse<String> response,
			String providerLabel,
			String apiKey
	) {
		int status = response.statusCode();
		String rawBody = response.body() == null ? "" : response.body();
		String redacted = ProviderException.redactSecrets(
				ProviderHttpHelper.truncateBody(rawBody),
				apiKey
		);
		Long suggestedDelayMs = parseSuggestedDelayMs(response.headers(), rawBody);
		ProviderException.ErrorKind kind = classifyStatusAndBody(status, rawBody);
		String message = providerLabel + " API error " + status + ": " + redacted;
		return new ProviderException(kind, status, suggestedDelayMs, providerLabel, message, redacted, null);
	}

	public static ProviderException fromThrowable(Throwable throwable, String providerLabel, String apiKey) {
		if (throwable instanceof ProviderException pe) {
			return pe;
		}
		String rawMsg = throwable.getMessage() == null ? throwable.getClass().getSimpleName() : throwable.getMessage();
		String redacted = ProviderException.redactSecrets(rawMsg, apiKey);

		if (throwable instanceof CancellationException || throwable instanceof InterruptedException) {
			return new ProviderException(
					ProviderException.ErrorKind.CANCELLED,
					null,
					null,
					providerLabel,
					providerLabel + " request cancelled",
					redacted,
					throwable
			);
		}
		if (throwable instanceof IOException) {
			return new ProviderException(
					ProviderException.ErrorKind.TRANSIENT,
					null,
					null,
					providerLabel,
					providerLabel + " network error: " + redacted,
					redacted,
					throwable
			);
		}
		ProviderException.ErrorKind kind = TRANSIENT_MESSAGE_PATTERN.matcher(rawMsg).find()
				? ProviderException.ErrorKind.TRANSIENT
				: ProviderException.ErrorKind.BAD_REQUEST;
		return new ProviderException(kind, null, null, providerLabel, providerLabel + ": " + redacted, redacted, throwable);
	}

	static ProviderException.ErrorKind classifyStatusAndBody(int status, String body) {
		String safeBody = body == null ? "" : body;

		if (status == 401 || status == 403) {
			return ProviderException.ErrorKind.AUTH_OR_QUOTA;
		}
		if (status == 429) {
			return HARD_QUOTA_PATTERN.matcher(safeBody).find()
					? ProviderException.ErrorKind.AUTH_OR_QUOTA
					: ProviderException.ErrorKind.TRANSIENT;
		}
		// 529 is Anthropic's overloaded_error status code.
		if (status == 500 || status == 502 || status == 503 || status == 504 || status == 524 || status == 529) {
			return ProviderException.ErrorKind.TRANSIENT;
		}
		if (status == 413 || (status == 400 && CONTEXT_OVERFLOW_PATTERN.matcher(safeBody).find())) {
			return ProviderException.ErrorKind.CONTEXT_OVERFLOW;
		}
		if (status >= 500) {
			return ProviderException.ErrorKind.TRANSIENT;
		}
		if (TRANSIENT_MESSAGE_PATTERN.matcher(safeBody).find() && status >= 400) {
			return ProviderException.ErrorKind.TRANSIENT;
		}
		return ProviderException.ErrorKind.BAD_REQUEST;
	}

	static Long parseSuggestedDelayMs(HttpHeaders headers, String body) {
		if (headers != null) {
			Optional<String> retryAfterMs = headers.firstValue("retry-after-ms");
			if (retryAfterMs.isPresent()) {
				try {
					double ms = Double.parseDouble(retryAfterMs.get().trim());
					if (Double.isFinite(ms) && ms >= 0) {
						return (long) Math.ceil(ms);
					}
				} catch (NumberFormatException ignored) {
					// Fall through to Retry-After header.
				}
			}

			Optional<String> retryAfter = headers.firstValue("retry-after");
			if (retryAfter.isPresent()) {
				String value = retryAfter.get().trim();
				try {
					double seconds = Double.parseDouble(value);
					if (Double.isFinite(seconds) && seconds >= 0) {
						return (long) Math.ceil(seconds * 1000.0);
					}
				} catch (NumberFormatException ignored) {
					try {
						long ms = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
								.toInstant().toEpochMilli() - Instant.now().toEpochMilli();
						if (ms > 0) {
							return ms;
						}
					} catch (DateTimeParseException ignoredDate) {
						// Fall through to body inspection.
					}
				}
			}
		}
		return parseGeminiRetryInfoMs(body);
	}

	static Long parseGeminiRetryInfoMs(String body) {
		if (body == null || !body.contains("retryDelay")) {
			return null;
		}
		try {
			JsonElement rootElem = JsonParser.parseString(body);
			if (!rootElem.isJsonObject()) {
				return null;
			}
			JsonObject root = rootElem.getAsJsonObject();
			JsonObject error = root.has("error") && root.get("error").isJsonObject()
					? root.getAsJsonObject("error")
					: null;
			if (error == null || !error.has("details") || !error.get("details").isJsonArray()) {
				return null;
			}
			JsonArray details = error.getAsJsonArray("details");
			for (JsonElement elem : details) {
				if (!elem.isJsonObject()) {
					continue;
				}
				JsonObject detail = elem.getAsJsonObject();
				String type = ProviderHttpHelper.optionalString(detail, "@type", "").toLowerCase(Locale.ROOT);
				if (!type.contains("retryinfo")) {
					continue;
				}
				String delay = ProviderHttpHelper.optionalString(detail, "retryDelay", "").trim();
				Matcher m = RETRY_DELAY_SECONDS_PATTERN.matcher(delay);
				if (m.matches()) {
					double seconds = Double.parseDouble(m.group(1));
					if (Double.isFinite(seconds) && seconds >= 0) {
						return (long) Math.ceil(seconds * 1000.0);
					}
				}
			}
		} catch (JsonSyntaxException | NumberFormatException ignored) {
			return null;
		}
		return null;
	}
}
