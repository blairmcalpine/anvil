package dev.anvil.core.provider;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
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
					+ "input token count[^.]{0,40}exceeds|request payload size exceeds",
			Pattern.CASE_INSENSITIVE
	);

	/**
	 * Quotas that waiting a minute will not fix. Gemini's free tier says "exceeded your current quota" for
	 * per-minute limits too, so only per-day, zero, and billing limits count.
	 */
	private static final Pattern HARD_QUOTA_PATTERN = Pattern.compile(
			"insufficient_quota|billing|per.?day|daily|limit: 0(?![0-9])|credit balance",
			Pattern.CASE_INSENSITIVE
	);

	private static final Pattern RETRY_IN_PATTERN = Pattern.compile(
			"(?:retry|try again) in ([0-9]+(?:\\.[0-9]+)?)\\s*(ms|s)\\b",
			Pattern.CASE_INSENSITIVE
	);

	private static final int MAX_USER_DETAIL_CHARS = 200;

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
		String rawBody = response.body() == null ? "" : response.body();
		Long suggestedDelayMs = parseSuggestedDelayMs(response.headers(), rawBody);
		return fromStatusAndBody(response.statusCode(), rawBody, suggestedDelayMs, providerLabel, apiKey);
	}

	/**
	 * Classifies an error reported inside a stream, after the request itself succeeded with status 200.
	 *
	 * @param error the provider's error object, with a {@code message} and a {@code code} or {@code type}
	 */
	static ProviderException fromStreamError(JsonObject error, String providerLabel, String apiKey) {
		JsonObject body = new JsonObject();
		body.add("error", error);
		String raw = body.toString();
		int status = streamErrorStatus(
				ProviderHttpHelper.optionalString(error, "code", ProviderHttpHelper.optionalString(error, "type", "")));
		return fromStatusAndBody(status, raw, parseSuggestedDelayMs(null, raw), providerLabel, apiKey);
	}

	/** A stream that ended before the reply did, as when a proxy drops the connection cleanly. */
	static ProviderException truncatedStream(String providerLabel) {
		String message = providerLabel + " stream ended before the response was complete";
		return new ProviderException(
				ProviderException.ErrorKind.TRANSIENT,
				null,
				null,
				providerLabel,
				message,
				message,
				null,
				"The reply from " + displayName(providerLabel) + " was cut off.");
	}

	/** The HTTP status the same error has when it is reported up front. Unknown ones count as transient. */
	private static int streamErrorStatus(String code) {
		if (code.matches("[45]\\d\\d")) {
			return Integer.parseInt(code);
		}
		return switch (code) {
			case "rate_limit_exceeded", "rate_limit_error", "insufficient_quota", "billing_error" -> 429;
			case "overloaded_error" -> 529;
			case "server_is_overloaded", "slow_down" -> 503;
			case "timeout_error" -> 504;
			case "authentication_error", "invalid_api_key" -> 401;
			case "permission_error" -> 403;
			case "not_found_error", "model_not_found" -> 404;
			case "request_too_large" -> 413;
			case "invalid_request_error", "invalid_prompt", "context_length_exceeded" -> 400;
			default -> 500;
		};
	}

	private static ProviderException fromStatusAndBody(
			int status, String rawBody, Long suggestedDelayMs, String providerLabel, String apiKey) {
		String redacted = ProviderHttpHelper.truncateBody(
				ProviderException.redactSecrets(rawBody, apiKey)
		);
		ProviderException.ErrorKind kind = classifyStatusAndBody(status, rawBody);
		String message = providerLabel + " API error " + status + ": " + redacted;
		String providerMessage = ProviderException.redactSecrets(extractErrorMessage(rawBody), apiKey);
		String userMessage = userMessage(kind, status, providerLabel, providerMessage);
		return new ProviderException(kind, status, suggestedDelayMs, providerLabel, message, redacted, null, userMessage);
	}

	/**
	 * A short headline for the transcript. Transient errors are retried, so their body text is noise; for
	 * terminal ones the provider's own explanation is usually the actionable part.
	 */
	static String userMessage(ProviderException.ErrorKind kind, int status, String providerLabel, String providerMessage) {
		String who = displayName(providerLabel);
		String headline = switch (kind) {
			case TRANSIENT -> switch (status) {
				case 429 -> "Rate limited by " + who + ".";
				case 503, 529 -> capitalize(who) + " is overloaded.";
				case 408, 504, 524 -> capitalize(who) + " timed out.";
				default -> capitalize(who) + " had a server error (" + status + ").";
			};
			case AUTH_OR_QUOTA -> switch (status) {
				case 401 -> capitalize(who) + " rejected the API key. Check it on the Model screen.";
				case 403 -> capitalize(who) + " denied access. Check your key and model on the Model screen.";
				default -> "Out of quota or credits on " + who + ".";
			};
			case CONTEXT_OVERFLOW -> "The conversation is too long for this model.";
			case CANCELLED -> "Request cancelled.";
			case BAD_REQUEST -> status == 404
					? capitalize(who) + " could not find that model or endpoint. Check Settings."
					: capitalize(who) + " rejected the request (" + status + ").";
		};
		if (kind == ProviderException.ErrorKind.TRANSIENT || providerMessage.isBlank()) {
			return headline;
		}
		return headline + " " + providerMessage;
	}

	/**
	 * Pulls the human-readable message out of an OpenAI, Anthropic, or Gemini error body
	 * ({@code {"error": {"message": ...}}}, {@code {"error": "..."}}, or {@code {"message": ...}}).
	 */
	static String extractErrorMessage(String body) {
		if (body == null || body.isBlank()) {
			return "";
		}
		String message = "";
		try {
			JsonElement root = JsonParser.parseString(body);
			if (root.isJsonArray() && !root.getAsJsonArray().isEmpty()) {
				root = root.getAsJsonArray().get(0);
			}
			if (root.isJsonObject()) {
				JsonObject obj = root.getAsJsonObject();
				JsonElement error = obj.get("error");
				if (error != null && error.isJsonObject()) {
					message = ProviderHttpHelper.optionalString(error.getAsJsonObject(), "message", "");
				} else if (error != null && error.isJsonPrimitive()) {
					message = error.getAsString();
				}
				if (message.isBlank()) {
					message = ProviderHttpHelper.optionalString(obj, "message", "");
				}
			}
		} catch (JsonSyntaxException | IllegalStateException ignored) {
			// Not JSON; plain-text bodies are rarely useful to a player.
		}
		String firstLine = message.strip().lines().findFirst().orElse("");
		return firstLine.length() <= MAX_USER_DETAIL_CHARS
				? firstLine
				: firstLine.substring(0, MAX_USER_DETAIL_CHARS) + "...";
	}

	static String displayName(String providerLabel) {
		if (providerLabel == null || providerLabel.isBlank() || providerLabel.startsWith("OpenAI-compatible")) {
			return "the provider";
		}
		return providerLabel;
	}

	private static String capitalize(String text) {
		return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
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
		String who = capitalize(displayName(providerLabel));
		if (throwable instanceof IOException) {
			String userMessage = throwable instanceof HttpTimeoutException
					? who + " stopped responding."
					: "Could not reach " + displayName(providerLabel) + ". Check your connection.";
			return new ProviderException(
					ProviderException.ErrorKind.TRANSIENT,
					null,
					null,
					providerLabel,
					providerLabel + " network error: " + redacted,
					redacted,
					throwable,
					userMessage
			);
		}
		boolean transientMessage = TRANSIENT_MESSAGE_PATTERN.matcher(rawMsg).find();
		ProviderException.ErrorKind kind = transientMessage
				? ProviderException.ErrorKind.TRANSIENT
				: ProviderException.ErrorKind.BAD_REQUEST;
		String userMessage = transientMessage
				? who + " is temporarily unavailable."
				: who + " returned an unexpected response.";
		return new ProviderException(
				kind, null, null, providerLabel, providerLabel + ": " + redacted, redacted, throwable, userMessage);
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
		if (status == 408 || status == 425 || status >= 500) {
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
		Long retryInfo = parseGeminiRetryInfoMs(body);
		return retryInfo != null ? retryInfo : parseRetryInMessageMs(body);
	}

	/** Reads hints like OpenAI's "Please try again in 1.5s" or Gemini's "Please retry in 40.2s". */
	static Long parseRetryInMessageMs(String body) {
		if (body == null) {
			return null;
		}
		Matcher m = RETRY_IN_PATTERN.matcher(body);
		if (!m.find()) {
			return null;
		}
		double value = Double.parseDouble(m.group(1));
		double ms = "ms".equalsIgnoreCase(m.group(2)) ? value : value * 1000.0;
		return Double.isFinite(ms) && ms >= 0 ? (long) Math.ceil(ms) : null;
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
