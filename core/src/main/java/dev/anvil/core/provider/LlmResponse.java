package dev.anvil.core.provider;

import dev.anvil.core.message.ContentBlock;

import java.util.List;

public record LlmResponse(List<ContentBlock> blocks, String stopReason, Usage usage) {

	public LlmResponse {
		blocks = List.copyOf(blocks);
		stopReason = stopReason == null ? "stop" : stopReason;
		usage = usage == null ? Usage.EMPTY : usage;
	}

	/** @param inputTokens prompt tokens that were neither read from nor written to the prompt cache */
	public record Usage(int inputTokens, int outputTokens, int cacheReadTokens, int cacheWriteTokens) {
		public static final Usage EMPTY = new Usage(0, 0);

		public Usage(int inputTokens, int outputTokens) {
			this(inputTokens, outputTokens, 0, 0);
		}

		/** What the conversation occupies after this reply, or 0 if the provider did not say. */
		public int contextTokens() {
			return inputTokens + cacheReadTokens + cacheWriteTokens + outputTokens;
		}
	}
}
