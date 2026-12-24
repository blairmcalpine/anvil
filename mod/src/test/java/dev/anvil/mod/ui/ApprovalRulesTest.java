package dev.anvil.mod.ui;

import dev.anvil.core.permission.PermissionDecision;
import dev.anvil.core.permission.PermissionRule;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApprovalRulesTest {

	@Test
	void alwaysSaysExactlyWhatItWillAllow() {
		assertEquals("\"Always\" allows these commands: /fill, /say", TranscriptLayout.alwaysSummary(List.of(
				new PermissionRule("run_commands", "fill", PermissionDecision.ALLOW),
				new PermissionRule("run_commands", "say", PermissionDecision.ALLOW))));
		assertEquals("\"Always\" allows every fill_box call.", TranscriptLayout.alwaysSummary(List.of(
				new PermissionRule("fill_box", "*", PermissionDecision.ALLOW))));
	}
}
