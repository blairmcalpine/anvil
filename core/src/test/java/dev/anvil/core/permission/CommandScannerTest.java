package dev.anvil.core.permission;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandScannerTest {

	@Test
	void slashesSpacingNamespacesAndAliasesNameTheSameCommand() {
		for (String command : List.of("tp @s 0 0 0", "/tp @s 0 0 0", "  /  minecraft:teleport   @s 0 0 0",
				"MINECRAFT:TP @s 0 0 0", "teleport\t@s 0 0 0")) {
			assertEquals(new CommandScanner.Scan(List.of("teleport"), true), CommandScanner.scan(command), command);
		}
		// run_commands drops one slash, so this is sent as "/set".
		assertEquals(List.of("/set"), CommandScanner.scan("//set stone").types());
		assertEquals(List.of("bukkit:ban"), CommandScanner.scan("bukkit:ban Steve").types());
	}

	@Test
	void everyCommandBehindExecuteOrReturnIsReported() {
		assertTypes("execute as @a at @s run ban Steve", "execute", "ban");
		assertTypes("minecraft:execute run minecraft:execute run tp @s 0 0 0", "execute", "execute", "teleport");
		assertTypes("return run kill @a", "return", "kill");
		assertTypes("execute summon tnt run say boom", "execute", "summon", "say");
		assertTypes("execute if function my:pack run say hi", "execute", "function", "say");
		assertTypes("execute if entity @a run", "execute", null);
		// "run" inside a quoted name or as a score holder must not hide the real command.
		assertTypes("execute as @e[name=\"x run say \"] run ban Steve", "execute", "say", "ban");
		// A score holder called "{" or a quote must not open a bracket that swallows the rest.
		assertTypes("execute if score { obj matches 1 run ban Steve }", "execute", "ban");
		assertTypes("execute if score \" obj matches 1 run ban Steve \"", "execute", "ban");
		assertTypes("execute if score run say matches 1 run ban Steve", "execute", "say", "ban");
		assertTypes("say I will run ban", "say");
	}

	@Test
	void unparseableOrIndirectCommandsAreNotCertain() {
		for (String command : List.of(
				"execute run",
				"execute run /ban Steve",
				"setblock 0 0 0 command_block{Command:\"ban Steve\"}",
				"tellraw @a {\"text\":\"x\",\"click_event\":{\"action\":\"run_command\",\"command\":\"/op me\"}}",
				"say hi\nban Steve",
				"* Steve")) {
			assertFalse(CommandScanner.scan(command).certain(), command);
		}
		assertTrue(CommandScanner.scan("say don't stop").certain());
	}

	private static void assertTypes(String command, String... expected) {
		boolean certain = expected[expected.length - 1] != null;
		List<String> types = java.util.Arrays.stream(expected).filter(java.util.Objects::nonNull).toList();
		assertEquals(new CommandScanner.Scan(types, certain), CommandScanner.scan(command), command);
	}
}
