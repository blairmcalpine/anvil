package dev.anvil.mod.config;

import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionDecision;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.permission.PermissionRule;
import dev.anvil.core.provider.Effort;
import dev.anvil.core.provider.ModelLimits;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
	void statusHudIsOnByDefaultAndOffPersists() throws IOException {
		assertTrue(AnvilConfig.defaults().showStatusHud());
		assertTrue(AnvilConfig.fromJsonObject(new JsonObject()).showStatusHud());
		Path path = tempDir.resolve("anvil.json");

		AnvilConfig.save(path, AnvilConfig.defaults().withStatusHud(false));

		assertFalse(AnvilConfig.loadOrCreate(path).showStatusHud());
	}

	@Test
	void otherChangesKeepTheStatusHudChoice() {
		AnvilConfig hidden = AnvilConfig.defaults().withStatusHud(false);

		assertFalse(hidden.withModel("openai", "", "k", "m", 0, "high", Map.of(), List.of()).showStatusHud());
		assertFalse(hidden.withGeneral(9, 1, 0, false, hidden.permissions(), List.of()).showStatusHud());
		assertFalse(hidden.withRules(List.of(
				new PermissionRule("run_commands", "fill", PermissionDecision.ALLOW))).showStatusHud());
	}

	@Test
	void anUnreadableFileIsKeptWhenDefaultsAreSavedOverIt() throws IOException {
		Path path = tempDir.resolve("anvil.json");
		String broken = "{\"apiKey\":\"my-key\", \"maxSteps\": }";
		Files.writeString(path, broken);

		AnvilConfig.Loaded loaded = AnvilConfig.load(path);
		assertEquals(AnvilConfig.defaults(), loaded.config());
		AnvilConfig.save(path, loaded.config());

		assertEquals(broken, Files.readString(loaded.setAside()));
		assertNull(AnvilConfig.load(path).setAside());
		try (var files = Files.list(tempDir)) {
			assertEquals(2, files.count(), "no temporary files left behind");
		}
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
	void modelAndGeneralSettingsAreSavedWithoutDroppingEachOther() throws IOException {
		AnvilConfig original = new AnvilConfig(
				"gemini", "", "user-key", "my-model", 7, 9_000, 3, 1, true,
				Map.of(PermissionKind.CHAT.name(), "DENY"),
				List.of(new PermissionRule("run_commands", "fill", PermissionDecision.ALLOW)));
		AnvilConfig.ChosenModel chosen = new AnvilConfig.ChosenModel(
				"anthropic|https://api.anthropic.com", "claude-new", 500_000, 64_000, 0, List.of("low", "high"));
		Path path = tempDir.resolve("anvil.json");

		AnvilConfig picked = original.withModel("anthropic", "", "other-key", "claude-new", 0, "high",
				Map.of("anthropic|https://api.anthropic.com", "other-key"), List.of(chosen));
		AnvilConfig.save(path, picked);
		AnvilConfig loaded = AnvilConfig.loadOrCreate(path);

		assertEquals(picked, loaded);
		assertEquals(original.permissions(), loaded.permissions());
		assertEquals(original.rules(), loaded.rules());
		assertEquals(7, loaded.maxSteps());
		assertEquals(chosen, loaded.chosenModel());
		assertEquals(new ModelLimits(500_000, 64_000), loaded.modelLimits());
		assertEquals(Effort.HIGH, loaded.toProviderConfig().effort());

		AnvilConfig general = loaded.withGeneral(9, 1, 0, false, loaded.permissions(), List.of());
		assertEquals("claude-new", general.model());
		assertEquals("high", general.effort());
		assertEquals(loaded.apiKeys(), general.apiKeys());
		assertEquals(loaded.recentModels(), general.recentModels());
	}

	@Test
	void anExistingConfigBehavesAsBeforeTheModelScreen() {
		JsonObject saved = new JsonObject();
		saved.addProperty("provider", "anthropic");
		saved.addProperty("model", "claude-sonnet-5-6");
		saved.addProperty("apiKey", "k");

		AnvilConfig loaded = AnvilConfig.fromJsonObject(saved);

		assertEquals(Effort.DEFAULT, loaded.toProviderConfig().effort());
		assertEquals("k", loaded.apiKey());
		assertEquals(ModelLimits.of("anthropic", "claude-sonnet-5-6"), loaded.modelLimits());
		assertEquals(0, loaded.contextTokenBudget());
	}

	@Test
	void savedDetailsAndEffortDoNotCarryOverToAnotherModel() {
		AnvilConfig.ChosenModel chosen = new AnvilConfig.ChosenModel(
				"openai|https://api.openai.com/v1", "gpt-5.4", 500_000, 64_000, 0, null);
		AnvilConfig config = AnvilConfig.defaults()
				.withModel("openai", "", "k", "gpt-5.4", 0, "max", Map.of(), List.of(chosen));
		// The provider listed no efforts, so the table is used, and "max" moves to the closest level.
		assertEquals(Effort.XHIGH, config.effectiveEffort());

		AnvilConfig edited = config.withModel("openai", "", "k", "typed-by-hand", 0, "max", Map.of(), List.of(chosen));
		assertNull(edited.chosenModel());
		assertEquals(ModelLimits.UNKNOWN, edited.modelLimits());
		assertEquals(Effort.DEFAULT, edited.effectiveEffort());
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
