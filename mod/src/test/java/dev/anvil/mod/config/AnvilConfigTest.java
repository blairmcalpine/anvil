package dev.anvil.mod.config;

import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.provider.ProviderPreset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnvilConfigTest {

	@TempDir
	Path tempDir;

	@Test
	void llmCompactionIsOnByDefaultAndPersists() throws IOException {
		assertTrue(AnvilConfig.defaults().llmCompaction());
		assertTrue(AnvilConfig.fromJsonObject(new JsonObject()).llmCompaction());

		JsonObject enabled = new JsonObject();
		enabled.addProperty("llmCompaction", true);
		Path path = tempDir.resolve("anvil.json");
		AnvilConfig.save(path, AnvilConfig.fromJsonObject(enabled));

		assertTrue(AnvilConfig.loadOrCreate(path).llmCompaction());
	}

	@Test
	void oldDefaultsInASavedFileAreUpgradedOnceAndLaterChoicesKept() throws IOException {
		Path path = tempDir.resolve("anvil.json");
		Files.writeString(path, "{\"maxSteps\":20,\"contextTokenBudget\":32000,\"llmCompaction\":false}");

		AnvilConfig upgraded = AnvilConfig.loadOrCreate(path);
		assertEquals(50, upgraded.maxSteps());
		assertEquals(0, upgraded.contextTokenBudget());
		assertTrue(upgraded.llmCompaction());

		AnvilConfig.save(path, new AnvilConfig(
				"openai", "", "", "m", 20, 9_000, 3, 1, false, upgraded.permissions()));
		AnvilConfig chosen = AnvilConfig.loadOrCreate(path);
		assertEquals(20, chosen.maxSteps());
		assertEquals(9_000, chosen.contextTokenBudget());
		assertFalse(chosen.llmCompaction());
	}

	@Test
	void presetChangesEndpointAndModelButNothingElse() throws IOException {
		AnvilConfig original = new AnvilConfig(
				"gemini", "", "user-key", "my-model", 7, 9_000, 3, 1, true,
				Map.of(PermissionKind.CHAT.name(), "DENY"));

		for (ProviderPreset preset : ProviderPreset.values()) {
			AnvilConfig applied = original.withPreset(preset);
			assertEquals(
					new AnvilConfig(preset.providerType(), preset.baseUrl(), "user-key", preset.defaultModel(),
							7, 9_000, 3, 1, true, original.permissions()),
					applied);

			Path path = tempDir.resolve(preset.id() + ".json");
			AnvilConfig.save(path, applied);
			AnvilConfig loaded = AnvilConfig.loadOrCreate(path);
			assertEquals(applied, loaded);
			assertEquals(Optional.of(preset), ProviderPreset.detect(loaded.provider(), loaded.baseUrl()));
			assertEquals(preset.requiresApiKey(), loaded.toProviderConfig().requiresApiKey());
		}
	}
}
