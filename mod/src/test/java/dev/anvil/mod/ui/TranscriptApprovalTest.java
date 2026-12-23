package dev.anvil.mod.ui;

import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranscriptApprovalTest {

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
