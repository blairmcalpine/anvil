package dev.anvil.core.agent;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Exponential backoff policy with jitter and bounded server-suggested retry delays,
 * modeled after opencode and pi-mono.
 */
public record RetryPolicy(
		int maxAttempts,
		long initialDelayMs,
		double backoffFactor,
		double jitterFactor,
		long maxDelayNoHeaderMs,
		long maxRetryAfterMs
) {
	private static final long SLEEP_SLICE_MS = 100;

	public RetryPolicy {
		if (maxAttempts < 0) {
			throw new IllegalArgumentException("maxAttempts must not be negative: " + maxAttempts);
		}
		if (initialDelayMs <= 0) {
			throw new IllegalArgumentException("initialDelayMs must be positive: " + initialDelayMs);
		}
		if (!Double.isFinite(backoffFactor) || backoffFactor < 1.0) {
			throw new IllegalArgumentException("backoffFactor must be >= 1.0: " + backoffFactor);
		}
		if (!Double.isFinite(jitterFactor) || jitterFactor < 0.0 || jitterFactor > 1.0) {
			throw new IllegalArgumentException("jitterFactor must be between 0.0 and 1.0: " + jitterFactor);
		}
		if (maxDelayNoHeaderMs <= 0) {
			throw new IllegalArgumentException("maxDelayNoHeaderMs must be positive: " + maxDelayNoHeaderMs);
		}
		if (maxRetryAfterMs <= 0) {
			throw new IllegalArgumentException("maxRetryAfterMs must be positive: " + maxRetryAfterMs);
		}
	}

	public static final int DEFAULT_MAX_ATTEMPTS = 8;

	/** Backs off 2s, 4s, 8s, 16s, then 30s per attempt: about two and a half minutes before giving up. */
	public static RetryPolicy defaults() {
		return new RetryPolicy(DEFAULT_MAX_ATTEMPTS, 2_000L, 2.0, 0.25, 30_000L, 90_000L);
	}

	public RetryPolicy withMaxAttempts(int attempts) {
		return new RetryPolicy(attempts, initialDelayMs, backoffFactor, jitterFactor, maxDelayNoHeaderMs, maxRetryAfterMs);
	}

	public static RetryPolicy none() {
		return new RetryPolicy(0, 1_000L, 2.0, 0.0, 1_000L, 1_000L);
	}

	/**
	 * Computes delay for 1-based retry {@code attempt}.
	 */
	public long delayMs(int attempt, Long suggestedDelayMs, double random01) {
		if (suggestedDelayMs != null && suggestedDelayMs >= 0) {
			return Math.min(suggestedDelayMs, maxRetryAfterMs);
		}
		double clampedRandom = Math.max(0.0, Math.min(1.0, random01));
		double exp = initialDelayMs * Math.pow(backoffFactor, Math.max(0, attempt - 1));
		long withJitter = (long) Math.ceil(exp + exp * jitterFactor * clampedRandom);
		return Math.min(withJitter, maxDelayNoHeaderMs);
	}

	/**
	 * Sleeps in short slices so cancellation stops the retry promptly.
	 *
	 * @return {@code true} if the full delay elapsed, {@code false} if cancelled or interrupted.
	 */
	public static boolean sleepInterruptibly(long delayMs, AtomicBoolean cancelled) {
		long deadlineNs = System.nanoTime() + Math.max(0, delayMs) * 1_000_000L;
		while (true) {
			if (cancelled != null && cancelled.get()) {
				return false;
			}
			long remainingNs = deadlineNs - System.nanoTime();
			if (remainingNs <= 0) {
				return true;
			}
			long sleepMs = Math.min((remainingNs + 999_999L) / 1_000_000L, SLEEP_SLICE_MS);
			try {
				Thread.sleep(Math.max(1, sleepMs));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
		}
	}
}
