package dev.anvil.mod.config;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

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
}
