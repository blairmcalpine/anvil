package dev.anvil.mod.ui;

import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionDecision;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.permission.PermissionRule;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApprovalRulesTest {

	@Test
	void alwaysSaysExactlyWhatItWillAllow() {
		assertEquals("\"Always\" allows these commands: /fill, /say", TranscriptLayout.alwaysSummary(List.of(
				new PermissionRule("run_commands", "fill", PermissionDecision.ALLOW),
				new PermissionRule("run_commands", "say", PermissionDecision.ALLOW))));
		assertEquals("\"Always\" allows every fill_box call.", TranscriptLayout.alwaysSummary(List.of(
				new PermissionRule("fill_box", "*", PermissionDecision.ALLOW))));
	}

	@Test
	void skippingWithAReasonReachesTheToolResult() {
		TranscriptStore store = new TranscriptStore();
		PermissionPolicy policy = PermissionPolicy.safeDefaults(store.approvalHandler(() -> false, toolName -> {}));
		Thread player = new Thread(() -> {
			while (store.pendingApproval() == null) {
				Thread.onSpinWait();
			}
			store.pendingApproval().deny("use spruce");
		});
		player.setDaemon(true);
		player.start();

		PermissionPolicy.Verdict verdict = assertTimeoutPreemptively(Duration.ofSeconds(5),
				() -> policy.check(PermissionKind.WORLD_ACTION, "fill_box", new JsonObject()));

		assertFalse(verdict.allowed());
		assertTrue(verdict.message().endsWith("said: use spruce"), verdict.message());
	}
}
