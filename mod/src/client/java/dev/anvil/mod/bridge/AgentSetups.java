package dev.anvil.mod.bridge;

import dev.anvil.core.agent.AgentConfig;
import dev.anvil.core.agent.AgentSetup;
import dev.anvil.core.agent.RetryPolicy;
import dev.anvil.core.provider.ModelLimits;
import dev.anvil.core.provider.ProviderConfig;
import dev.anvil.core.provider.ProviderFactory;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.config.AnvilConfig;

/** Turns the saved settings into what a session sends its requests with. */
final class AgentSetups {

	private AgentSetups() {}

	/** @throws IllegalArgumentException for an unsupported provider type */
	static AgentSetup create(AnvilConfig config, ProviderConfig providerConfig) {
		ModelLimits limits = config.modelLimits();
		return new AgentSetup(
				ProviderFactory.create(providerConfig),
				new AgentConfig(
						AgentConfig.DEFAULT_SYSTEM_PROMPT,
						config.maxSteps(),
						ToolResult.DEFAULT_MAX_CHARS,
						limits.contextBudget(config.contextTokenBudget()),
						0,
						limits.requestOutputTokens(),
						RetryPolicy.defaults().withMaxAttempts(config.maxRetries()),
						config.maxRetainedImages(),
						AgentConfig.DEFAULT_DOOM_LOOP_THRESHOLD,
						config.llmCompaction(),
						AgentConfig.DEFAULT_COMPACTION_TIMEOUT_MS));
	}
}
