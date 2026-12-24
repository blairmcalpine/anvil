package dev.anvil.core.permission;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PermissionPolicyTest {

	private final List<List<PermissionRule>> prompts = new ArrayList<>();
	private final PermissionPolicy policy = PermissionPolicy.safeDefaults(new PermissionPolicy.ApprovalHandler() {
		@Override
		public boolean approve(PermissionKind kind, String toolName, JsonObject arguments) {
			return false;
		}

		@Override
		public PermissionPolicy.Reply reply(
				PermissionKind kind, String toolName, JsonObject arguments, List<PermissionRule> always) {
			prompts.add(always);
			return new PermissionPolicy.Reply(false, "");
		}
	});

	@Test
	void alwaysAllowsOnlyTheCommandTypesThatWereShown() {
		List<PermissionRule> always = evaluate("/fill 0 0 0 1 1 1 stone", "say done", "fill 1 1 1 2 2 2 air").always();
		assertEquals(List.of(allow("fill"), allow("say")), always);

		policy.addRules(always);

		assertDecision(PermissionDecision.ALLOW, "  minecraft:fill 0 0 0 1 1 1 dirt");
		assertDecision(PermissionDecision.ASK, "kill @a");
		assertDecision(PermissionDecision.ASK, "say hi", "kill @a");
		assertEquals(List.of(allow("kill")), evaluate("say hi", "kill @a").always());
	}

	@Test
	void executeCannotCarryACommandPastItsRule() {
		policy.addRules(List.of(allow("execute"), allow("say")));

		assertDecision(PermissionDecision.ALLOW, "execute as @a run say hi");
		assertDecision(PermissionDecision.ASK, "execute as @a run ban Steve");
		assertDecision(PermissionDecision.ASK, "execute as @e[name=\"x run say \"] run ban Steve");

		policy.addRules(List.of(deny("ban")));
		assertDecision(PermissionDecision.DENY, "execute at @p run minecraft:ban Steve");
	}

	@Test
	void anExplicitDenyBeatsARememberedAllow() {
		policy.addRules(List.of(deny("/tp"), allow("teleport"), allow("*")));

		assertDecision(PermissionDecision.DENY, "teleport @s 0 0 0");
		assertDecision(PermissionDecision.DENY, "say hi", "tp @s 0 0 0");

		policy.setRule(PermissionKind.COMMAND, PermissionDecision.DENY);
		assertDecision(PermissionDecision.DENY, "say hi");
	}

	@Test
	void aDenyCoversPluginNamespacesAndAnAskRuleCoversUnreadableCommands() {
		policy.setRule(PermissionKind.COMMAND, PermissionDecision.ALLOW);
		policy.addRules(List.of(deny("ban"), new PermissionRule("run_commands", "op", PermissionDecision.ASK)));

		assertDecision(PermissionDecision.DENY, "essentials:ban Steve");
		assertDecision(PermissionDecision.ASK, "op Steve {text:\"run_command\"}");
	}

	@Test
	void amongOtherRulesTheLastMatchWins() {
		policy.addRules(List.of(allow("*"), new PermissionRule("run_*", "op", PermissionDecision.ASK)));

		assertDecision(PermissionDecision.ALLOW, "kill @a");
		assertDecision(PermissionDecision.ASK, "op Steve");
		policy.addRules(List.of(allow("op")));
		assertDecision(PermissionDecision.ALLOW, "op Steve");
	}

	@Test
	void anUncertainCommandAsksAndOffersNoAlways() {
		policy.addRules(List.of(allow("*")));
		String hidden = "setblock 0 0 0 command_block{Command:\"op me\"}";

		assertEquals(new PermissionPolicy.Evaluation(PermissionDecision.ASK, List.of()), evaluate(hidden));

		policy.setRule(PermissionKind.COMMAND, PermissionDecision.ALLOW);
		assertDecision(PermissionDecision.ALLOW, hidden);
		// With something to protect, what cannot be read has to be approved by the player.
		policy.addRules(List.of(deny("op")));
		assertDecision(PermissionDecision.ASK, hidden);
	}

	@Test
	void anAskRuleAlsoCoversCommandsThatCannotBeRead() {
		policy.setRule(PermissionKind.COMMAND, PermissionDecision.ALLOW);
		policy.addRules(List.of(new PermissionRule(PermissionRule.COMMANDS_TOOL, "ban", PermissionDecision.ASK)));

		assertDecision(PermissionDecision.ASK, "setblock 0 0 0 command_block{Command:\"ban me\"}");
	}

	@Test
	void aRuleForOneToolDoesNotCoverTheRest() {
		List<PermissionRule> always =
				policy.evaluate(PermissionKind.WORLD_ACTION, "fill_box", new JsonObject()).always();
		assertEquals(List.of(new PermissionRule("fill_box", "*", PermissionDecision.ALLOW)), always);
		policy.addRules(always);

		assertEquals(true, policy.isPermitted(PermissionKind.WORLD_ACTION, "fill_box", new JsonObject()));
		assertEquals(false, policy.isPermitted(PermissionKind.WORLD_ACTION, "clone_region", new JsonObject()));
		assertEquals(1, prompts.size());
	}

	private PermissionPolicy.Evaluation evaluate(String... commands) {
		JsonArray array = new JsonArray();
		for (String command : commands) {
			array.add(command);
		}
		JsonObject args = new JsonObject();
		args.add("commands", array);
		return policy.evaluate(PermissionKind.COMMAND, "run_commands", args);
	}

	private void assertDecision(PermissionDecision expected, String... commands) {
		assertEquals(expected, evaluate(commands).decision(), String.join(" | ", commands));
	}

	private static PermissionRule allow(String pattern) {
		return new PermissionRule("run_commands", pattern, PermissionDecision.ALLOW);
	}

	private static PermissionRule deny(String pattern) {
		return new PermissionRule("run_commands", pattern, PermissionDecision.DENY);
	}
}
