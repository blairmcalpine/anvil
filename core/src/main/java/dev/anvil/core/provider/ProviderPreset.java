package dev.anvil.core.provider;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Built-in provider presets: a starting point for provider type, base URL, and model.
 * Presets never carry credentials.
 *
 * <p>Every default model has to accept tool calls through Anvil's adapter as is, and should accept
 * images because the render tools return them. For OpenAI that means a model whose reasoning effort
 * defaults to {@code none}: Chat Completions rejects tools on models that reason by default.
 */
public enum ProviderPreset {
	OPENAI("openai", "OpenAI", "openai", "https://api.openai.com/v1", "gpt-5.4-mini", true),
	ANTHROPIC("anthropic", "Anthropic", "anthropic", "https://api.anthropic.com", "claude-sonnet-5-6", true),
	GEMINI("gemini", "Gemini", "gemini", "https://generativelanguage.googleapis.com", "gemini-3.8-flash", true),
	OPENROUTER("openrouter", "OpenRouter", "openrouter", "https://openrouter.ai/api/v1",
			"anthropic/claude-sonnet-5.6", true),
	GROQ("groq", "Groq", "groq", "https://api.groq.com/openai/v1", "qwen/qwen3.8-27b", true),
	OLLAMA("ollama", "Ollama", "ollama", "http://localhost:11434/v1", "qwen3.8", false);

	private final String id;
	private final String displayName;
	private final String providerType;
	private final String baseUrl;
	private final String defaultModel;
	private final boolean requiresApiKey;

	ProviderPreset(
			String id,
			String displayName,
			String providerType,
			String baseUrl,
			String defaultModel,
			boolean requiresApiKey
	) {
		this.id = id;
		this.displayName = displayName;
		this.providerType = providerType;
		this.baseUrl = baseUrl;
		this.defaultModel = defaultModel;
		this.requiresApiKey = requiresApiKey;
	}

	public String id() {
		return id;
	}

	public String displayName() {
		return displayName;
	}

	/** The {@link ProviderConfig#type()} this preset selects. */
	public String providerType() {
		return providerType;
	}

	public String baseUrl() {
		return baseUrl;
	}

	public String defaultModel() {
		return defaultModel;
	}

	public boolean requiresApiKey() {
		return requiresApiKey;
	}

	public ProviderPreset next() {
		ProviderPreset[] all = values();
		return all[(ordinal() + 1) % all.length];
	}

	/**
	 * The preset whose endpoint these settings point at. The model is ignored, and a blank base URL
	 * counts as the preset's own. Scheme and host case, default ports, and trailing slashes do not
	 * matter; any other difference makes the endpoint custom.
	 */
	public static Optional<ProviderPreset> detect(String providerType, String baseUrl) {
		String type = providerType == null ? "" : providerType.trim().toLowerCase(Locale.ROOT);
		String url = stripTrailingSlashes(baseUrl);
		for (ProviderPreset preset : values()) {
			if (preset.providerType.equals(type) && (url.isEmpty() || isSameEndpoint(url, preset.baseUrl))) {
				return Optional.of(preset);
			}
		}
		return Optional.empty();
	}

	/**
	 * The base URL to keep after the provider type is changed by hand. A URL on another preset's host
	 * and port, whatever its path, is cleared so the new provider uses its own endpoint and its API
	 * key is not sent to another vendor. Other URLs, and any URL under {@code openai-compatible},
	 * are kept.
	 */
	public static String baseUrlForProviderType(String newType, String baseUrl) {
		if ("openai-compatible".equals(newType)) {
			return baseUrl;
		}
		URI uri = parse(stripTrailingSlashes(baseUrl));
		for (ProviderPreset preset : values()) {
			if (!preset.providerType.equals(newType) && isSameServer(uri, URI.create(preset.baseUrl))) {
				return "";
			}
		}
		return baseUrl;
	}

	private static boolean isSameEndpoint(String url, String presetUrl) {
		URI uri = parse(url);
		URI preset = URI.create(presetUrl);
		return isSameServer(uri, preset)
				&& uri.getScheme() != null
				&& uri.getScheme().equalsIgnoreCase(preset.getScheme())
				&& uri.getRawUserInfo() == null
				&& uri.getRawQuery() == null
				&& Objects.equals(uri.getRawPath(), preset.getRawPath());
	}

	private static boolean isSameServer(URI uri, URI preset) {
		return uri != null
				&& uri.getHost() != null
				&& uri.getHost().equalsIgnoreCase(preset.getHost())
				&& explicitPort(uri) == explicitPort(preset);
	}

	/** The port, or -1 when it is absent or the default for the scheme. */
	private static int explicitPort(URI uri) {
		int port = uri.getPort();
		boolean isDefault = (port == 443 && "https".equalsIgnoreCase(uri.getScheme()))
				|| (port == 80 && "http".equalsIgnoreCase(uri.getScheme()));
		return isDefault ? -1 : port;
	}

	private static URI parse(String url) {
		try {
			return URI.create(url);
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	private static String stripTrailingSlashes(String url) {
		String trimmed = url == null ? "" : url.trim();
		while (trimmed.endsWith("/")) {
			trimmed = trimmed.substring(0, trimmed.length() - 1);
		}
		return trimmed;
	}
}
