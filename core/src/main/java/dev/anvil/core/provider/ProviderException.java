package dev.anvil.core.provider;

import java.util.Objects;

/**
 * Structured error thrown by LLM provider adapters so the harness can distinguish
 * transient rate limits/outages from context overflow, auth/quota errors, and bad requests.
 */
public final class ProviderException extends RuntimeException {

	public enum ErrorKind {
		/** Rate limit (429), 5xx/529 overload, timeout, or transient network failure. */
		TRANSIENT,
		/** Prompt/history exceeded the model's context window (compact once and retry). */
		CONTEXT_OVERFLOW,
		/** Invalid key, forbidden, or hard daily/billing quota exhaustion (terminal). */
		AUTH_OR_QUOTA,
		/** Client error such as malformed request or unknown model (terminal). */
		BAD_REQUEST,
		/** Request cancelled by user abort or interrupt (never retry). */
		CANCELLED
	}

	private final ErrorKind kind;
	private final Integer statusCode;
	private final Long suggestedDelayMs;
	private final String providerLabel;
	private final String redactedBody;
	private final String userMessage;

	public ProviderException(
			ErrorKind kind,
			Integer statusCode,
			Long suggestedDelayMs,
			String providerLabel,
			String message,
			String redactedBody,
			Throwable cause
	) {
		this(kind, statusCode, suggestedDelayMs, providerLabel, message, redactedBody, cause, null);
	}

	/**
	 * @param userMessage short plain-language summary for the transcript; {@code message} stays the
	 *     technical detail for logs. Falls back to {@code message} when blank.
	 */
	public ProviderException(
			ErrorKind kind,
			Integer statusCode,
			Long suggestedDelayMs,
			String providerLabel,
			String message,
			String redactedBody,
			Throwable cause,
			String userMessage
	) {
		super(message, cause);
		this.kind = Objects.requireNonNull(kind, "kind must not be null");
		this.statusCode = statusCode;
		this.suggestedDelayMs = suggestedDelayMs;
		this.providerLabel = providerLabel == null ? "provider" : providerLabel;
		this.redactedBody = redactedBody == null ? "" : redactedBody;
		this.userMessage = userMessage == null || userMessage.isBlank() ? message : userMessage;
	}

	public String userMessage() {
		return userMessage == null ? "" : userMessage;
	}

	public ErrorKind kind() {
		return kind;
	}

	public Integer statusCode() {
		return statusCode;
	}

	public Long suggestedDelayMs() {
		return suggestedDelayMs;
	}

	public String providerLabel() {
		return providerLabel;
	}

	public String redactedBody() {
		return redactedBody;
	}

	public boolean isRetryable() {
		return kind == ErrorKind.TRANSIENT;
	}

	/**
	 * Redacts an API key (and any obvious bearer/key query occurrences) from text before
	 * storing or displaying it in UI, chat, or session logs.
	 */
	public static String redactSecrets(String text, String apiKey) {
		if (text == null || text.isEmpty()) {
			return "";
		}
		String out = text;
		if (apiKey != null && !apiKey.isBlank()) {
			out = out.replace(apiKey, "[REDACTED]");
		}
		return out
				.replaceAll("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}", "$1[REDACTED]")
				.replaceAll("(?i)([?&](?:key|api_key|api-key|access_token)=)[^&\\s]+", "$1[REDACTED]")
				.replaceAll("(?i)(x-api-key:\\s*)\\S+", "$1[REDACTED]")
				.replaceAll("sk-[A-Za-z0-9_-]{16,}", "[REDACTED]");
	}
}
