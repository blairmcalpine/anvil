package dev.anvil.mod.bridge;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class CommandRegionsTest {

	@Test
	void commandsThatCannotTouchBlocksDoNotCutOffEarlierBuilds() {
		CommandRegions.Result result = CommandRegions.parse(List.of(
				"time set day", "minecraft:give @s stone", "tp @s 0 64 0", "setblock 1 2 3 stone"));

		assertNull(result.cannotUndo());
		assertEquals(List.of(UndoHistory.Box.at(1, 2, 3)), result.regions());
	}

	@Test
	void commandsThatMightChangeBlocksStillEndTheHistory() {
		for (String command : List.of(
				"summon tnt", "place feature oak", "function build:house", "execute run time set day",
				"fill ~ ~ ~ ~5 ~5 ~5 stone")) {
			assertNotNull(CommandRegions.parse(List.of(command)).cannotUndo(), command);
		}
	}
}
