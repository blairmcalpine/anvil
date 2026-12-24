package dev.anvil.core.permission;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DeclineReasonTest {

	@Test
	void thePlayersReasonBecomesTheToolResult() {
		PermissionPolicy policy = PermissionPolicy.safeDefaults(new PermissionPolicy.ApprovalHandler() {
			@Override
			public boolean approve(PermissionKind kind, String toolName, JsonObject arguments) {
				return false;
			}

			@Override
			public PermissionPolicy.Reply reply(
					PermissionKind kind, String toolName, JsonObject arguments, List<PermissionRule> always) {
				return new PermissionPolicy.Reply(false, "  No, use spruce instead ");
			}
		});

		assertEquals(
				new PermissionPolicy.Verdict(
						false, "The player declined this fill_box call and said: No, use spruce instead"),
				policy.check(PermissionKind.WORLD_ACTION, "fill_box", new JsonObject()));
	}
}
