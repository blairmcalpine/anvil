package dev.anvil.mod.config;

import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionDecision;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.permission.PermissionRule;
import dev.anvil.core.provider.ProviderPreset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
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
				"openai", "", "", "m", 20, 9_000, 3, 1, false, upgraded.permissions(), List.of()));
		AnvilConfig chosen = AnvilConfig.loadOrCreate(path);
		assertEquals(20, chosen.maxSteps());
		assertEquals(9_000, chosen.contextTokenBudget());
		assertFalse(chosen.llmCompaction());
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

	@Test
	void oldConfigsKeepEveryPromptAndDenyForBuilds() {
		// WORLD_ACTION, COMMAND as saved by a version where builds were gated by COMMAND; then the result.
		String[][] cases = {
				{"ALLOW", "ASK", "ASK"},
				{"ALLOW", "ALLOW", "ALLOW"},
				{"ALLOW", "DENY", "DENY"},
				{"ASK", "ALLOW", "ASK"},
				{"ASK", "ASK", "ASK"},
				{"DENY", "ALLOW", "DENY"},
				{"DENY", "ASK", "DENY"},
				{null, null, "ASK"},
				{null, "ALLOW", "ALLOW"},
				{"ALLOW", "garbage", "ASK"},
				{"deny", "allow", "DENY"},
		};
		for (String[] c : cases) {
			JsonObject permissions = new JsonObject();
			if (c[0] != null) {
				permissions.addProperty("WORLD_ACTION", c[0]);
			}
			if (c[1] != null) {
				permissions.addProperty("COMMAND", c[1]);
			}
			JsonObject saved = new JsonObject();
			saved.add("permissions", permissions);

			assertEquals(c[2], AnvilConfig.fromJsonObject(saved).permissions().get("WORLD_ACTION"),
					c[0] + "/" + c[1]);
		}
		assertEquals("ASK", AnvilConfig.fromJsonObject(new JsonObject()).permissions().get("WORLD_ACTION"));
	}

	@Test
	void theMigrationIsWrittenBackSoLaterHandEditsStick() throws IOException {
		Path path = tempDir.resolve("anvil.json");
		Files.writeString(path, "{\"permissions\":{\"WORLD_ACTION\":\"ALLOW\",\"COMMAND\":\"ASK\"}}");

		AnvilConfig.loadOrCreate(path);

		assertTrue(Files.readString(path).contains("\"rules\""));
		assertTrue(Files.readString(path).contains("\"WORLD_ACTION\": \"ASK\""));
	}

	@Test
	void aChoiceMadeAfterTheMigrationIsNotMigratedAgain() throws IOException {
		Path path = tempDir.resolve("anvil.json");
		AnvilConfig allowBuilds = new AnvilConfig("openai", "", "", "m", 1, 1, 1, 1, false,
				Map.of("WORLD_ACTION", "ALLOW", "COMMAND", "ASK"), List.of());

		AnvilConfig.save(path, allowBuilds);

		assertEquals("ALLOW", AnvilConfig.loadOrCreate(path).permissions().get("WORLD_ACTION"));
	}
}
