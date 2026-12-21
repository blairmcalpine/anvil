package dev.anvil.core.provider;

import java.util.Objects;

public final class ProviderFactory {

	private ProviderFactory() {}

	public static LlmProvider create(ProviderConfig config) {
		Objects.requireNonNull(config, "config must not be null");
		return switch (config.type()) {
			case "anthropic" -> new AnthropicProvider(config);
			case "gemini" -> new GeminiProvider(config);
			case "openai", "openai-compatible", "openrouter", "groq", "ollama" -> new OpenAiCompatibleProvider(config);
			default -> throw new IllegalArgumentException(
					"Unsupported provider type: '" + config.type()
							+ "'. Use openai, openai-compatible, openrouter, groq, ollama, anthropic, or gemini."
			);
		};
	}
}
