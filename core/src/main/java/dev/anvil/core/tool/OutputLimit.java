package dev.anvil.core.tool;

import java.util.Objects;

/**
 * How much of a tool's output reaches the model, and which part survives when it is longer.
 *
 * @param maxChars the tool's own limit, or 0 for the agent's default
 * @param hint tells the model how to get what was cut
 */
public record OutputLimit(int maxChars, Keep keep, String hint) {

	public static final OutputLimit DEFAULT =
			new OutputLimit(0, Keep.HEAD_TAIL, "Narrow the request (a smaller region, filter, or limit) to see the rest.");

	public OutputLimit {
		if (maxChars < 0) {
			throw new IllegalArgumentException("maxChars must not be negative: " + maxChars);
		}
		Objects.requireNonNull(keep, "keep must not be null");
		hint = hint == null ? "" : hint;
	}

	public enum Keep {
		/** Output that reads from the start. */
		HEAD,
		/** Output whose newest lines are at the end, such as logs. */
		TAIL,
		/** Keeps both ends, so a closing summary or error is not lost. */
		HEAD_TAIL
	}
}
