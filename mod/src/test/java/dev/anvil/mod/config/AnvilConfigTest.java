package dev.anvil.mod.config;

import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionDecision;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.permission.PermissionRule;
import dev.anvil.core.provider.ProviderPreset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnvilConfigTest {

	@TempDir
	Path tempDir;

	@Test
	void llmCompactionIsOptInAndPersists() throws IOException {
		assertFalse(AnvilConfig.defaults().llmCompaction());
		assertFalse(AnvilConfig.fromJsonObject(new JsonObject()).llmCompaction());

		JsonObject enabled = new JsonObject();
		enabled.addProperty("llmCompaction", true);
		Path path = tempDir.resolve("anvil.json");
		AnvilConfig.save(path, AnvilConfig.fromJsonObject(enabled));

		assertTrue(AnvilConfig.loadOrCreate(path).llmCompaction());
	}

	@Test
	void presetChangesEndpointAndModelButNothingElse() throws IOException {
		AnvilConfig original = new AnvilConfig(
				"gemini", "", "user-key", "my-model", 7, 9_000, 3, 1, true,
				Map.of(PermissionKind.CHAT.name(), "DENY"),
				List.of(new PermissionRule("run_commands", "fill", PermissionDecision.ALLOW)));

		for (ProviderPreset preset : ProviderPreset.values()) {
			AnvilConfig applied = original.withPreset(preset);
			assertEquals(
					new AnvilConfig(preset.providerType(), preset.baseUrl(), "user-key", preset.defaultModel(),
							7, 9_000, 3, 1, true, original.permissions(), original.rules()),
					applied);

			Path path = tempDir.resolve(preset.id() + ".json");
			AnvilConfig.save(path, applied);
			AnvilConfig loaded = AnvilConfig.loadOrCreate(path);
			assertEquals(applied, loaded);
			assertEquals(Optional.of(preset), ProviderPreset.detect(loaded.provider(), loaded.baseUrl()));
			assertEquals(preset.requiresApiKey(), loaded.toProviderConfig().requiresApiKey());
		}
	}

	@Test
	void rememberedRulesPersistWithoutDuplicates() throws IOException {
		PermissionRule fill = new PermissionRule("run_commands", "fill", PermissionDecision.ALLOW);
		PermissionRule ban = new PermissionRule("run_commands", "ban", PermissionDecision.DENY);
		Path path = tempDir.resolve("anvil.json");

		AnvilConfig.save(path, AnvilConfig.defaults().withRules(List.of(fill, ban)).withRules(List.of(fill)));

		assertEquals(List.of(ban, fill), AnvilConfig.loadOrCreate(path).rules());
	}
}
