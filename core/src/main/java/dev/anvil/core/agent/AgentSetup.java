package dev.anvil.core.agent;

import dev.anvil.core.provider.LlmProvider;

import java.util.Objects;

/**
 * The model a session talks to and the limits that go with it. A session asks for it before every
 * request, so the player can change model while a run is going.
 */
public record AgentSetup(LlmProvider provider, AgentConfig config) {
	public AgentSetup {
		Objects.requireNonNull(provider, "provider must not be null");
		Objects.requireNonNull(config, "config must not be null");
	}
}
