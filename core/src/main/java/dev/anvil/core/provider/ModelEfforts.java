package dev.anvil.core.provider;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static dev.anvil.core.provider.Effort.HIGH;
import static dev.anvil.core.provider.Effort.LOW;
import static dev.anvil.core.provider.Effort.MAX;
import static dev.anvil.core.provider.Effort.MEDIUM;
import static dev.anvil.core.provider.Effort.MINIMAL;
import static dev.anvil.core.provider.Effort.NONE;
import static dev.anvil.core.provider.Effort.XHIGH;

/**
 * Effort levels for models whose list endpoint does not say, taken from the vendors' docs in December
 * 2026. Add a model only with levels from its vendor. OpenRouter and Ollama report their own.
 */
public final class ModelEfforts {

	private static final List<Effort> LOW_TO_HIGH = List.of(LOW, MEDIUM, HIGH);
	private static final List<Effort> NONE_TO_HIGH = List.of(NONE, LOW, MEDIUM, HIGH);
	private static final List<Effort> MINIMAL_TO_HIGH = List.of(MINIMAL, LOW, MEDIUM, HIGH);
	private static final List<Effort> LOW_TO_XHIGH = List.of(LOW, MEDIUM, HIGH, XHIGH);
	private static final List<Effort> NONE_TO_XHIGH = List.of(NONE, LOW, MEDIUM, HIGH, XHIGH);
	private static final List<Effort> LOW_TO_MAX = List.of(LOW, MEDIUM, HIGH, XHIGH, MAX);
	private static final List<Effort> NONE_TO_MAX = List.of(NONE, LOW, MEDIUM, HIGH, XHIGH, MAX);

	private static final List<Entry> TABLE = List.of(
			// https://developers.openai.com/api/docs/models
			entry("openai", "gpt-(6\\.3-astra|6\\.2-sol)", LOW_TO_MAX),
			entry("openai", "gpt-(6\\.1-terra|6-luna|5\\.6(-(sol|terra|luna))?)", NONE_TO_MAX),
			entry("openai", "gpt-5\\.(5|4(-(mini|nano))?|2)", NONE_TO_XHIGH),
			entry("openai", "gpt-5\\.1", NONE_TO_HIGH),
			entry("openai", "gpt-5(-(mini|nano))?", MINIMAL_TO_HIGH),
			entry("openai", "o3(-mini)?|o4-mini", LOW_TO_HIGH),
			// https://platform.claude.com/docs/en/build-with-claude/effort
			entry("anthropic", "claude-(opus-5-[56]|sonnet-5-[56])", LOW_TO_MAX),
			entry("anthropic", "claude-(opus-(4-[78]|5)|sonnet-5|haiku-5-5)", NONE_TO_MAX),
			entry("anthropic", "claude-(opus|sonnet)-4-6", List.of(NONE, LOW, MEDIUM, HIGH, MAX)),
			// Thinking budgets rather than effort levels, except Opus 4.5 which takes both.
			entry("anthropic", "claude-(sonnet-4(-5)?|haiku-4-5|opus-4(-[15])?)", LOW_TO_HIGH),
			// https://ai.google.dev/gemini-api/docs/generate-content/thinking
			entry("gemini", "gemini-(3\\.8-flash|3\\.1-pro-preview|4-carbon)", LOW_TO_HIGH),
			entry("gemini", "gemini-4-(neon|hydrogen)", LOW_TO_XHIGH),
			entry("gemini", "gemini-(3\\.6-flash|3\\.5-flash-lite|3\\.1-flash-lite|3-flash-preview)", MINIMAL_TO_HIGH),
			entry("gemini", "gemini-3-pro-preview", List.of(LOW, HIGH)),
			// 2.5 takes a budget, and Pro cannot turn thinking off.
			entry("gemini", "gemini-2\\.5-flash(-lite)?", NONE_TO_HIGH),
			entry("gemini", "gemini-2\\.5-pro", LOW_TO_HIGH),
			// https://console.groq.com/docs/reasoning
			entry("groq", "openai/gpt-oss-(20|120)b", LOW_TO_HIGH),
			entry("groq", "qwen/qwen3\\.8-27b", NONE_TO_HIGH),
			entry("groq", "meta-models/muse-spark-open", LOW_TO_XHIGH)
	);

	private static final String SNAPSHOT = "(-\\d{8}|-\\d{4}-\\d{2}-\\d{2})?";

	private ModelEfforts() {}

	/** The documented levels, or {@code null} when they are not known. */
	public static List<Effort> known(String providerType, String model) {
		if (model == null) {
			return null;
		}
		String id = model.toLowerCase(Locale.ROOT).replaceFirst("^models/", "");
		for (Entry entry : TABLE) {
			if (entry.providerType().equals(providerType) && entry.pattern().matcher(id).matches()) {
				return entry.efforts();
			}
		}
		return null;
	}

	private static Entry entry(String providerType, String regex, List<Effort> efforts) {
		return new Entry(providerType, Pattern.compile("(" + regex + ")" + SNAPSHOT), efforts);
	}

	private record Entry(String providerType, Pattern pattern, List<Effort> efforts) {}
}
