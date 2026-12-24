package dev.anvil.core.provider;

import dev.anvil.core.message.Message;
import dev.anvil.core.tool.ToolRegistry;

import java.util.List;
import java.util.Objects;

public record LlmRequest(
		String systemPrompt,
		List<Message> messages,
		List<ToolRegistry.ToolSpec> tools,
		int maxTokens,
		String sessionId
) {
	public LlmRequest {
		systemPrompt = systemPrompt == null ? "" : systemPrompt;
		Objects.requireNonNull(messages, "messages must not be null");
		messages = List.copyOf(messages);
		tools = tools == null ? List.of() : List.copyOf(tools);
		if (maxTokens <= 0) {
			throw new IllegalArgumentException("maxTokens must be positive: " + maxTokens);
		}
		sessionId = sessionId == null ? "" : sessionId;
	}

	public LlmRequest(String systemPrompt, List<Message> messages, List<ToolRegistry.ToolSpec> tools, int maxTokens) {
		this(systemPrompt, messages, tools, maxTokens, "");
	}
}
