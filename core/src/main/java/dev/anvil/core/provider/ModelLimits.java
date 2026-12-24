package dev.anvil.core.provider;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Context window and maximum output of the preset models and main families, taken from the vendors'
 * model pages in December 2026. Add a model only with numbers from its vendor.
 */
public record ModelLimits(int contextWindow, int maxOutputTokens) {

	/** Gives the same 32,000-token history budget every model had before this table. */
	public static final ModelLimits UNKNOWN = new ModelLimits(48_384, 16_384);

	/** More than any one reply needs, so asking for a model's full 128K would only raise rate limit use. */
	private static final int MAX_REQUEST_OUTPUT_TOKENS = 32_768;
	/**
	 * A million-token window does not mean a player wants to pay to resend that much on every step, and
	 * OpenAI and Google charge long prompts at a higher rate. A budget set in config overrides this.
	 */
	private static final int MAX_DEFAULT_CONTEXT_BUDGET = 200_000;

	private static final List<Entry> TABLE = List.of(
			// https://platform.claude.com/docs/en/about-claude/models/overview
			entry("claude-(opus|sonnet)-(5(-\\d)?|4-[678])", 1_000_000, 128_000),
			entry("claude-haiku-5-5", 1_000_000, 128_000),
			entry("claude-(sonnet-4(-5)?|haiku-4-5|opus-4-5)", 200_000, 64_000),
			entry("claude-opus-4(-1)?", 200_000, 32_000),
			// https://developers.openai.com/api/docs/models
			entry("gpt-5\\.4-mini", 400_000, 128_000),
			entry("gpt-5\\.4", 1_050_000, 128_000),
			entry("gpt-(6\\.3-astra|6\\.2-sol|6\\.1-terra|6-luna)", 1_050_000, 128_000),
			entry("gpt-4\\.1", 1_047_576, 32_768),
			// https://ai.google.dev/gemini-api/docs/models
			entry("gemini-(3\\.8-flash|3\\.5-flash-lite|3\\.1-pro-preview|2\\.5-flash|2\\.5-pro)", 1_048_576, 65_536),
			// https://console.groq.com/docs/models
			entry("qwen/qwen3\\.8-27b", 131_072, 16_384),
			entry("openai/gpt-oss-(20|120)b", 131_072, 65_536),
			entry("llama-3\\.3-70b-versatile", 131_072, 32_768)
	);

	/** Dated snapshots, such as {@code -20250514} or {@code -2026-03-17}, share their model's limits. */
	private static final String SNAPSHOT = "(-\\d{8}|-\\d{4}-\\d{2}-\\d{2})?";

	public static ModelLimits of(String providerType, String model) {
		// Ollama serves whatever context length it was started with, which is often far below the model's.
		if ("ollama".equals(providerType) || model == null) {
			return UNKNOWN;
		}
		String id = model.toLowerCase(Locale.ROOT).replaceFirst("^models/", "");
		// OpenRouter prefixes the vendor and writes Claude versions with a dot.
		if (id.startsWith("anthropic/")) {
			id = id.substring("anthropic/".length()).replace('.', '-');
		} else if ("openrouter".equals(providerType)) {
			id = id.replaceFirst("^(openai|google)/(?!gpt-oss)", "");
		}
		for (Entry entry : TABLE) {
			if (entry.pattern().matcher(id).matches()) {
				return entry.limits();
			}
		}
		return UNKNOWN;
	}

	/**
	 * Numbers from the provider's model list win over the table, and the table over the fallback.
	 *
	 * @param contextWindow from the provider, or 0 if it did not say
	 * @param maxOutputTokens from the provider, or 0 if it did not say
	 */
	public static ModelLimits resolve(String providerType, String model, int contextWindow, int maxOutputTokens) {
		ModelLimits bundled = of(providerType, model);
		if (contextWindow <= 0 && maxOutputTokens <= 0) {
			return bundled;
		}
		int context = contextWindow > 0 ? contextWindow : bundled.contextWindow;
		int output = maxOutputTokens > 0 ? maxOutputTokens : bundled.maxOutputTokens;
		// Some servers report an output limit as large as the window, which would leave no room for history.
		return new ModelLimits(context, output > context / 2 ? Math.max(1, context / 4) : output);
	}

	/** The output limit to request. */
	public int requestOutputTokens() {
		return Math.min(maxOutputTokens, MAX_REQUEST_OUTPUT_TOKENS);
	}

	/**
	 * How large the whole request may grow before older turns are compacted: the window less room for the
	 * reply, as in pi. A positive {@code configured} value is the player's choice and wins.
	 */
	public int contextBudget(int configured) {
		return configured > 0 ? configured : Math.min(contextWindow - requestOutputTokens(), MAX_DEFAULT_CONTEXT_BUDGET);
	}

	private static Entry entry(String regex, int contextWindow, int maxOutputTokens) {
		return new Entry(Pattern.compile(regex + SNAPSHOT), new ModelLimits(contextWindow, maxOutputTokens));
	}

	private record Entry(Pattern pattern, ModelLimits limits) {}
}
