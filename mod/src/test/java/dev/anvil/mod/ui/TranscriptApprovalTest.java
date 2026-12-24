package dev.anvil.mod.ui;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import dev.anvil.core.permission.PermissionKind;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranscriptApprovalTest {

	@Test
	void approvalShowsEveryCommandAndArgument() {
		JsonObject commands = JsonParser.parseString("{\"commands\":[\"kill @e\",\"say hi\"]}").getAsJsonObject();
		assertEquals(List.of("commands (2):", "  kill @e", "  say hi"), TranscriptLayout.approvalDetails(commands));

		JsonObject box = JsonParser.parseString("{\"x1\":1,\"y1\":2,\"z1\":3,\"x2\":40,\"y2\":5,\"z2\":60,"
				+ "\"block\":\"minecraft:lava\"}").getAsJsonObject();
		assertEquals(List.of("x1=1  y1=2  z1=3  x2=40  y2=5  z2=60  block=minecraft:lava"),
				TranscriptLayout.approvalDetails(box));
	}

	@Test
	void stopThatMissedThePublishedRequestIsStillSeen() {
		TranscriptStore store = new TranscriptStore();
		// A stop that runs first finds nothing to cancel.
		store.cancelPendingApproval();

		assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertFalse(
				store.awaitApproval(PermissionKind.COMMAND, "run_it", new JsonObject(), () -> {
					// The check must come after publishing, or a stop could land in between.
					assertNotNull(store.pendingApproval());
					return true;
				})));

		assertNull(store.pendingApproval());
		assertTrue(store.snapshotEntries().isEmpty());
	}
}
