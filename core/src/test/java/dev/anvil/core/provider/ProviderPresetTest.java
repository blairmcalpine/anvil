package dev.anvil.core.provider;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class ProviderPresetTest {

	@Test
	void catalogHasTheSixBuiltInProviders() {
		assertEquals(
				List.of("openai", "anthropic", "gemini", "openrouter", "groq", "ollama"),
				Arrays.stream(ProviderPreset.values()).map(ProviderPreset::id).toList());
	}

	@Test
	void everyPresetIsUsableByItsProvider() {
		for (ProviderPreset preset : ProviderPreset.values()) {
			assertFalse(preset.displayName().isBlank(), preset.id());
			assertFalse(preset.defaultModel().isBlank(), preset.id());
			assertFalse(URI.create(preset.baseUrl()).getHost().isBlank(), preset.id());
			assertEquals(preset.id(), preset.providerType());

			ProviderConfig explicit = new ProviderConfig(
					preset.providerType(), preset.baseUrl(), "", preset.defaultModel(), 0);
			ProviderConfig implicit = new ProviderConfig(preset.providerType(), "", "", preset.defaultModel(), 0);
			assertEquals(implicit.resolvedBaseUrl(), explicit.resolvedBaseUrl(), preset.id());
			assertEquals(preset.requiresApiKey(), explicit.requiresApiKey(), preset.id());
			assertDoesNotThrow(() -> ProviderFactory.create(explicit), preset.id());
		}
	}

	@Test
	void onlyOllamaNeedsNoApiKey() {
		for (ProviderPreset preset : ProviderPreset.values()) {
			assertEquals(preset != ProviderPreset.OLLAMA, preset.requiresApiKey(), preset.id());
		}
	}

	@Test
	void detectsPresetByTypeAndEndpoint() {
		for (ProviderPreset preset : ProviderPreset.values()) {
			assertEquals(Optional.of(preset), ProviderPreset.detect(preset.providerType(), preset.baseUrl()));
			assertEquals(Optional.of(preset), ProviderPreset.detect(preset.providerType(), ""));
			assertEquals(Optional.of(preset), ProviderPreset.detect(preset.providerType(), preset.baseUrl() + "/"));
		}
		assertEquals(Optional.of(ProviderPreset.GROQ), ProviderPreset.detect(" Groq ", null));
		assertEquals(Optional.empty(), ProviderPreset.detect("openai", "http://localhost:1234/v1"));
		assertEquals(Optional.empty(), ProviderPreset.detect("openai-compatible", ""));
	}

	@Test
	void changingProviderDropsOnlyPresetEndpoints() {
		String openai = ProviderPreset.OPENAI.baseUrl();
		assertEquals("", ProviderPreset.baseUrlForProviderType("anthropic", openai));
		assertEquals("", ProviderPreset.baseUrlForProviderType("anthropic", openai + "/"));
		assertEquals(openai, ProviderPreset.baseUrlForProviderType("openai-compatible", openai));
		assertEquals("https://proxy.example/v1",
				ProviderPreset.baseUrlForProviderType("anthropic", "https://proxy.example/v1"));
	}

	@Test
	void detectTreatsEquivalentUrlsAsTheSameEndpoint() {
		assertDetects(ProviderPreset.OPENAI, "openai", "HTTPS://API.OpenAI.com/v1");
		assertDetects(ProviderPreset.OPENAI, "openai", "https://api.openai.com:443/v1/");
		assertDetects(ProviderPreset.OLLAMA, "ollama", "http://LOCALHOST:11434/v1");
		assertEquals(Optional.empty(), ProviderPreset.detect(null, ""));
		assertEquals(Optional.empty(), ProviderPreset.detect(null, ProviderPreset.OPENAI.baseUrl()));
	}

	@Test
	void detectRejectsCustomEndpoints() {
		for (ProviderPreset preset : ProviderPreset.values()) {
			assertEquals(Optional.empty(),
					ProviderPreset.detect(preset.providerType(), "https://proxy.example/v1"), preset.id());
			assertEquals(Optional.empty(),
					ProviderPreset.detect(preset.providerType(), preset.baseUrl() + "/extra"), preset.id());
		}
		for (String url : List.of(
				"http://api.openai.com/v1",
				"https://api.openai.com:8443/v1",
				"https://api.openai.com/V1",
				"https://api.openai.com/v1?region=eu",
				"https://user@api.openai.com/v1",
				"api.openai.com/v1",
				"not a url")) {
			assertEquals(Optional.empty(), ProviderPreset.detect("openai", url), url);
		}
		assertEquals(Optional.empty(), ProviderPreset.detect("ollama", "http://localhost:1234/v1"));
	}

	@Test
	void changingProviderDropsPresetHostVariants() {
		for (String url : List.of(
				"https://API.openai.com/v1",
				"HTTPS://api.openai.com:443/v1",
				"http://api.openai.com:80/v1",
				"http://api.openai.com/v1",
				"https://api.anthropic.com/v1",
				"https://openrouter.ai",
				" https://api.groq.com/openai/v1/ ",
				"http://LocalHost:11434")) {
			assertEquals("", ProviderPreset.baseUrlForProviderType("gemini", url), url);
		}
		assertEquals("https://api.anthropic.com/v1",
				ProviderPreset.baseUrlForProviderType("anthropic", "https://api.anthropic.com/v1"));
	}

	@Test
	void changingProviderKeepsOtherUrls() {
		for (String url : List.of(
				"",
				"   ",
				"https://api.openai.com:8443/v1",
				"http://localhost:1234/v1",
				"http://localhost/v1",
				"https://api.openai.com.proxy.example/v1",
				"https://proxy.example/api.openai.com/v1",
				"not a url")) {
			assertEquals(url, ProviderPreset.baseUrlForProviderType("anthropic", url), url);
		}
		assertNull(ProviderPreset.baseUrlForProviderType("anthropic", null));
	}

	private static void assertDetects(ProviderPreset expected, String type, String url) {
		assertEquals(Optional.of(expected), ProviderPreset.detect(type, url), url);
	}

	@Test
	void nextCyclesThroughEveryPreset() {
		ProviderPreset preset = ProviderPreset.OPENAI;
		for (int i = 0; i < ProviderPreset.values().length; i++) {
			assertEquals(ProviderPreset.values()[i], preset);
			preset = preset.next();
		}
		assertEquals(ProviderPreset.OPENAI, preset);
	}
}
