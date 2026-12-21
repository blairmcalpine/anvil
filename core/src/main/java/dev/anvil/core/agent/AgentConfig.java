package dev.anvil.core.agent;

import dev.anvil.core.tool.ToolResult;

import java.util.Objects;

/**
 * Runtime guardrails and tuning knobs for the agent loop.
 */
public record AgentConfig(
		String systemPrompt,
		int maxSteps,
		int maxToolOutputChars,
		int contextTokenBudget,
		int keepRecentMessages,
		int maxOutputTokens
) {
	public static final int DEFAULT_MAX_OUTPUT_TOKENS = 4_096;

	public static final String DEFAULT_SYSTEM_PROMPT = """
			You are Anvil, an AI assistant living inside a Minecraft client.
			You interact with the world the same way a player does:
			- Use read tools first to inspect your position, health, game mode, inventory, and surroundings.
			- In survival without cheats, rely on player actions (look, move, mine, place, attack, chat).
			- In creative or when commands are permitted, you can also run slash commands.
			- Never fabricate world state; verify outcomes with tool calls.
			- Keep replies concise and clear for an in-game chat overlay.
			""";

	public AgentConfig {
		systemPrompt = Objects.requireNonNullElse(systemPrompt, DEFAULT_SYSTEM_PROMPT);
		if (maxSteps <= 0) {
			throw new IllegalArgumentException("maxSteps must be positive: " + maxSteps);
		}
		if (maxToolOutputChars <= 0) {
			throw new IllegalArgumentException("maxToolOutputChars must be positive: " + maxToolOutputChars);
		}
		if (contextTokenBudget <= 0) {
			throw new IllegalArgumentException("contextTokenBudget must be positive: " + contextTokenBudget);
		}
		if (keepRecentMessages < 0) {
			throw new IllegalArgumentException("keepRecentMessages must not be negative: " + keepRecentMessages);
		}
		if (maxOutputTokens <= 0) {
			throw new IllegalArgumentException("maxOutputTokens must be positive: " + maxOutputTokens);
		}
	}

	public AgentConfig(
			String systemPrompt,
			int maxSteps,
			int maxToolOutputChars,
			int contextTokenBudget,
			int keepRecentMessages
	) {
		this(systemPrompt, maxSteps, maxToolOutputChars, contextTokenBudget, keepRecentMessages, DEFAULT_MAX_OUTPUT_TOKENS);
	}

	public static AgentConfig defaults() {
		return new AgentConfig(
				DEFAULT_SYSTEM_PROMPT,
				20,
				ToolResult.DEFAULT_MAX_CHARS,
				32_000,
				12,
				DEFAULT_MAX_OUTPUT_TOKENS
		);
	}
}
