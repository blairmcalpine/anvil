package dev.anvil.mod.ui;

import dev.anvil.core.provider.Effort;
import dev.anvil.core.provider.ModelInfo;
import dev.anvil.core.provider.ModelLimits;
import dev.anvil.core.provider.ProviderPreset;
import dev.anvil.mod.config.AnvilConfig;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelDraftTest {

	private static final ModelInfo SMALL = new ModelInfo(
			"small", "Small", 64_000, 8_000, true, false, List.of(Effort.LOW, Effort.HIGH), null, 0);

	@Test
	void switchingProviderNeverCarriesTheKeyAlong() {
		ModelDraft draft = new ModelDraft(config("openai", "", "openai-secret", "gpt-5.4", "default", 0));
		String openai = draft.endpoint();

		for (int i = 0; i < ProviderPreset.values().length; i++) {
			draft.nextProvider();
			assertEquals("", draft.apiKey(), draft.providerName());
			assertEquals("", draft.connection().apiKey());
		}
		draft.nextProvider();

		assertEquals(openai, draft.endpoint());
		assertEquals("openai-secret", draft.apiKey());
	}

	@Test
	void anotherAddressAsksForItsOwnKey() {
		ModelDraft draft = new ModelDraft(config("openai", "", "openai-secret", "gpt-5.4", "default", 0));

		draft.setBaseUrl("https://proxy.example/v1");
		assertEquals("", draft.apiKey());
		draft.setApiKey("proxy-secret");

		draft.setBaseUrl("");
		assertEquals("openai-secret", draft.apiKey());
		AnvilConfig saved = draft.applyTo(AnvilConfig.defaults());
		assertEquals(Map.of(
				"openai|https://api.openai.com/v1", "openai-secret",
				"openai|https://proxy.example/v1", "proxy-secret"), saved.apiKeys());
	}

	@Test
	void eachProviderComesBackWithItsKeyAndLastModel() {
		ModelDraft draft = new ModelDraft(config("openai", "", "openai-secret", "gpt-5.4", "default", 0));
		draft.nextProvider();
		assertEquals(ProviderPreset.ANTHROPIC.defaultModel(), draft.model());
		draft.setApiKey("claude-secret");
		draft.select("claude-opus-5-6", null);
		AnvilConfig saved = draft.applyTo(AnvilConfig.defaults());

		assertEquals("anthropic", saved.provider());
		assertEquals("claude-secret", saved.apiKey());

		ModelDraft again = new ModelDraft(saved);
		for (int i = 0; i < ProviderPreset.values().length; i++) {
			again.nextProvider();
		}
		assertEquals("OpenAI", again.providerName());
		assertEquals("openai-secret", again.apiKey());
		again.nextProvider();
		assertEquals("claude-opus-5-6", again.model());
		assertEquals("claude-secret", again.apiKey());
	}

	@Test
	void anUnsupportedEffortAndContextAreAdjustedVisiblyAndComeBack() {
		ModelDraft draft = new ModelDraft(config("openai", "", "k", "gpt-5.4", "xhigh", 600_000));
		assertEquals(Effort.XHIGH, draft.effort());
		assertEquals("", draft.adjustment());

		draft.select("small", SMALL);

		assertEquals(Effort.HIGH, draft.effort());
		assertEquals(56_000, draft.context());
		assertEquals("No XHigh effort on this model; using High.", draft.adjustment());

		draft.select("gpt-5.4", null);
		assertEquals(Effort.XHIGH, draft.effort());
		assertEquals(600_000, draft.context());

		draft.select("small", SMALL);
		AnvilConfig saved = draft.applyTo(AnvilConfig.defaults());
		assertEquals("high", saved.effort());
		assertEquals(56_000, saved.contextTokenBudget());
		assertEquals(new ModelLimits(64_000, 8_000), saved.modelLimits());
		assertEquals(Effort.HIGH, saved.toProviderConfig().effort());
	}

	@Test
	void effortCyclesThroughOnlyWhatTheModelHas() {
		ModelDraft draft = new ModelDraft(config("openai", "", "k", "small", "default", 0));
		draft.select("small", SMALL);

		draft.cycleEffort();
		assertEquals(Effort.LOW, draft.effort());
		draft.cycleEffort();
		assertEquals(Effort.HIGH, draft.effort());
		draft.cycleEffort();
		assertEquals(Effort.DEFAULT, draft.effort());

		draft.select("never-heard-of-it", null);
		assertTrue(!draft.effortAdjustable());
		draft.cycleEffort();
		assertEquals(Effort.DEFAULT, draft.effort());
	}

	@Test
	void contextStepsStopAtTheWindowLessRoomForTheReply() {
		ModelDraft draft = new ModelDraft(config("anthropic", "", "k", "claude-opus-5-6", "default", 0));
		assertEquals("Automatic: 200K of 1M", draft.contextLabel());
		assertEquals(
				List.of(0, 16_000, 32_000, 64_000, 128_000, 200_000, 400_000, 600_000, 800_000, 967_232),
				draft.contextChoices());

		draft.stepContext(1);
		assertEquals("16K of 1M", draft.contextLabel());
		draft.stepContext(-1);
		draft.stepContext(-1);
		assertEquals(0, draft.context());

		draft.select("mystery", null);
		assertEquals("Automatic: 32K (window unknown)", draft.contextLabel());
	}

	@Test
	void theLoadedListUpdatesTheSelectedModelAndSurvivesARestart() {
		ModelDraft draft = new ModelDraft(config("openrouter", "", "k", "small", "high", 0));
		assertEquals(Effort.DEFAULT, draft.effort());

		draft.catalog(List.of(SMALL));

		assertEquals(Effort.HIGH, draft.effort());
		AnvilConfig saved = draft.applyTo(AnvilConfig.defaults());
		assertEquals(64_000, new ModelDraft(saved).limits().contextWindow());
		assertEquals(List.of("small"), new ModelDraft(saved).recentIds());
	}

	@Test
	void ollamaOffersSizesUpToWhatTheModelHoldsWithoutClaimingToKnowTheWindow() {
		ModelDraft draft = new ModelDraft(config("ollama", "", "", "q", "default", 0));
		draft.select("q", new ModelInfo("q", null, 0, 0, true, false, null, null, 262_144));

		assertEquals("Automatic: 32K (window unknown)", draft.contextLabel());
		assertEquals(245_760, draft.contextChoices().getLast());
	}

	@Test
	void savingNeedsAModelAndAnAddress() {
		ModelDraft draft = new ModelDraft(config("openai", "", "", "gpt-5.4", "default", 0));
		assertNull(draft.saveProblem());
		assertNotNull(draft.listProblem());
		for (int i = 0; i < ProviderPreset.values().length; i++) {
			draft.nextProvider();
		}
		assertEquals("Custom", draft.providerName());
		assertEquals("Enter the server's base URL.", draft.saveProblem());
		draft.setBaseUrl("http://localhost:1234/v1");
		assertEquals("Pick a model, or type its ID and press Enter.", draft.saveProblem());
		assertNull(draft.listProblem());
	}

	private static AnvilConfig config(
			String provider, String baseUrl, String key, String model, String effort, int context) {
		return AnvilConfig.defaults().withModel(provider, baseUrl, key, model, context, effort, Map.of(), List.of());
	}
}
