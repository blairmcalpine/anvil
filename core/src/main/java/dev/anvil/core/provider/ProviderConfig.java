package dev.anvil.core.provider;

import java.net.URI;
import java.util.Locale;

/**
 * User-supplied provider configuration.
 *
 * Supported types:
 * - "openai" (default baseUrl: https://api.openai.com/v1)
 * - "openai-compatible" (custom baseUrl for OpenRouter, Groq, Ollama, LM Studio, vLLM, etc.)
 * - "openrouter" (default baseUrl: https://openrouter.ai/api/v1)
 * - "groq" (default baseUrl: https://api.groq.com/openai/v1)
 * - "ollama" (default baseUrl: http://localhost:11434/v1)
 * - "anthropic" (default baseUrl: https://api.anthropic.com)
 * - "gemini" (default baseUrl: https://generativelanguage.googleapis.com)
 */
public record ProviderConfig(
		String type,
		String baseUrl,
		String apiKey,
		String model,
		int timeoutSeconds,
		Effort effort
) {
	public static final int DEFAULT_TIMEOUT_SECONDS = 90;

	public ProviderConfig {
		type = type == null || type.isBlank() ? "openai" : type.trim().toLowerCase(Locale.ROOT);
		baseUrl = baseUrl == null ? "" : baseUrl.trim();
		apiKey = apiKey == null ? "" : apiKey.trim();
		model = model == null ? "" : model.trim();
		timeoutSeconds = timeoutSeconds <= 0 ? DEFAULT_TIMEOUT_SECONDS : timeoutSeconds;
		effort = effort == null ? Effort.DEFAULT : effort;
	}

	public ProviderConfig(String type, String baseUrl, String apiKey, String model, int timeoutSeconds) {
		this(type, baseUrl, apiKey, model, timeoutSeconds, Effort.DEFAULT);
	}

	/**
	 * What an API key belongs to. A key is only ever sent with the provider type and exact address it was
	 * entered for; scheme and host case, default ports, and trailing slashes do not matter.
	 */
	public String endpoint() {
		return type + "|" + normalize(resolvedBaseUrl());
	}

	private static String normalize(String url) {
		try {
			URI uri = URI.create(url);
			if (uri.getScheme() == null || uri.getHost() == null || uri.getRawUserInfo() != null) {
				return url;
			}
			String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
			int port = uri.getPort();
			boolean standard = (port == 443 && "https".equals(scheme)) || (port == 80 && "http".equals(scheme));
			return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (port < 0 || standard ? "" : ":" + port)
					+ uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
		} catch (IllegalArgumentException e) {
			return url;
		}
	}

	public String resolvedBaseUrl() {
		if (!baseUrl.isEmpty()) {
			String trimmed = baseUrl;
			while (trimmed.endsWith("/")) {
				trimmed = trimmed.substring(0, trimmed.length() - 1);
			}
			return trimmed;
		}
		return switch (type) {
			case "anthropic" -> "https://api.anthropic.com";
			case "gemini" -> "https://generativelanguage.googleapis.com";
			case "openrouter" -> "https://openrouter.ai/api/v1";
			case "groq" -> "https://api.groq.com/openai/v1";
			case "ollama" -> "http://localhost:11434/v1";
			default -> "https://api.openai.com/v1";
		};
	}

	public boolean requiresApiKey() {
		return switch (type) {
			case "ollama" -> false;
			case "openai-compatible" -> baseUrl.isEmpty();
			default -> true;
		};
	}
}
