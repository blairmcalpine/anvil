package dev.anvil.core.provider;

import dev.anvil.core.message.ContentBlock;

import java.util.List;

public record LlmResponse(List<ContentBlock> blocks, String stopReason, Usage usage) {

	public LlmResponse {
		blocks = List.copyOf(blocks);
		stopReason = stopReason == null ? "stop" : stopReason;
		usage = usage == null ? Usage.EMPTY : usage;
	}

	public record Usage(int inputTokens, int outputTokens) {
		public static final Usage EMPTY = new Usage(0, 0);
	}
}
