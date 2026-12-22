package dev.anvil.mod.bridge;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class UndoAndDispatcherTest {

	@Test
	void dispatcherNeverSplitsAtomicGroupsAcrossTicks() {
		Deque<List<String>> pending = new ArrayDeque<>(List.of(
				List.of("cmd1"),
				List.of("door_lower", "door_upper"),
				List.of("cmd4")
		));

		List<String> tick1 = new ArrayList<>();
		int used1 = CommandDispatcher.drainGroupsForBudget(pending, 2, tick1);
		assertEquals(1, used1);
		assertEquals(List.of("cmd1"), tick1);

		List<String> tick2 = new ArrayList<>();
		int used2 = CommandDispatcher.drainGroupsForBudget(pending, 2, tick2);
		assertEquals(2, used2);
		assertEquals(List.of("door_lower", "door_upper"), tick2);

		List<String> tick3 = new ArrayList<>();
		int used3 = CommandDispatcher.drainGroupsForBudget(pending, 2, tick3);
		assertEquals(1, used3);
		assertEquals(List.of("cmd4"), tick3);
	}

	@Test
	void undoCompilesRunLengthEncodedRestoreCommandsAndEvictsOldest() {
		UndoHistory.clear();
		UndoHistory.Snapshot snap = new UndoHistory.Snapshot(
				"fill_box",
				"minecraft:overworld",
				0,
				64,
				0,
				3,
				64,
				0,
				new String[]{"stone", "oak_planks"},
				new int[]{0, 0, 1, 1},
				false
		);
		assertEquals(
				List.of("fill 0 64 0 1 64 0 stone", "fill 2 64 0 3 64 0 oak_planks"),
				UndoHistory.compileRestoreCommands(snap)
		);

		for (int i = 0; i < UndoHistory.MAX_SNAPSHOTS + 5; i++) {
			UndoHistory.push(snap);
		}
		assertEquals(UndoHistory.MAX_SNAPSHOTS, UndoHistory.size());
		UndoHistory.clear();
	}
}
