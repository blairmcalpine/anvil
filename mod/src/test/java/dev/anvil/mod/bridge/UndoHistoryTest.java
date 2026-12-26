package dev.anvil.mod.bridge;

import dev.anvil.core.tool.ToolContext;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UndoHistoryTest {

	private static final ToolContext CONTEXT = ToolContext.noop();

	private final FakeWorld world = new FakeWorld();
	private final UndoHistory history = new UndoHistory(world);
	private final UndoHistory.Request first = new UndoHistory.Request(1);
	private final UndoHistory.Request second = new UndoHistory.Request(2);

	@Test
	void availabilityFollowsEditsUndoRedoAndDisconnect() {
		assertFalse(history.canUndo());
		assertFalse(history.canRedo());

		fill(first, 0, 0, "dirt");
		assertTrue(history.canUndo());
		assertFalse(history.canRedo());

		history.undo(CONTEXT);
		assertFalse(history.canUndo());
		assertTrue(history.canRedo());

		history.redo(CONTEXT);
		history.clear();
		assertFalse(history.canUndo());
		assertFalse(history.canRedo());
	}

	@Test
	void undoStaysAvailableToExplainWhyItCannotGoBack() {
		world.unloaded = true;
		fill(first, 0, 0, "dirt");

		assertTrue(history.canUndo());
	}

	@Test
	void anEditWithoutAnUndoPointIsNeverSkippedOver() {
		fill(first, 0, 3, "stone");
		world.unloaded = true;
		String note = fill(second, 10, 12, "glass");
		world.unloaded = false;

		assertTrue(note.contains("not loaded"), note);
		UndoHistory.Outcome outcome = history.undo(CONTEXT);
		assertFalse(outcome.success());
		assertTrue(outcome.message().contains("Can't undo further"), outcome.message());
		assertEquals("stone", world.at(0));
		assertEquals("glass", world.at(10));
	}

	@Test
	void changingDimensionMidUndoStopsItAndItCanBeFinishedLater() {
		fill(first, 0, 0, "stone");
		fill(first, 5, 5, "glass");
		world.commandsBeforePortal = 1;

		assertFalse(history.undo(CONTEXT).success());
		assertEquals("stone", world.at(0));

		world.dimension = "minecraft:overworld";
		assertTrue(history.undo(CONTEXT).success());
		assertEquals("air", world.at(0));
		assertEquals("air", world.at(5));
	}

	@Test
	void anUnrevertibleEditInsideARequestStopsUndoThere() {
		fill(first, 0, 0, "stone");
		UndoHistory.runAs(first, () -> history.apply(
				"run_commands", List.of(), "Anvil can't tell what '/summon tnt' changes", CONTEXT,
				() -> world.send(List.of(), CONTEXT)));
		fill(first, 5, 5, "glass");

		UndoHistory.Outcome outcome = history.undo(CONTEXT);

		assertTrue(outcome.success());
		assertTrue(outcome.message().contains("Could not revert the rest") && outcome.message().contains("/summon tnt"),
				outcome.message());
		assertEquals("air", world.at(5));
		assertEquals("stone", world.at(0));
		assertFalse(history.undo(CONTEXT).success());
	}

	@Test
	void editsTooLargeForOneGameTickAreCapturedInPieces() {
		UndoHistory.Box box = UndoHistory.Box.of(0, 0, 0, 39, 39, 39);
		UndoHistory.runAs(first, () -> history.apply("build_blueprint", List.of(box), null, CONTEXT, () -> {
			world.blocks.put(new Pos(39, 39, 39), "stone");
			return world.send(List.of(), CONTEXT);
		}));

		assertTrue(world.largestCapture <= UndoHistory.CAPTURE_SLICE_VOXELS);
		assertTrue(history.undo(CONTEXT).success());
		assertEquals("air", world.blocks.get(new Pos(39, 39, 39)));
	}

	@Test
	void aRequestLargerThanOneEditCanStillBeUndone() {
		for (int i = 0; i < 3; i++) {
			UndoHistory.Box box = UndoHistory.Box.of(0, i * 20, 0, 99, i * 20 + 19, 99);
			UndoHistory.runAs(first, () -> history.apply(
					"build_blueprint", List.of(box), null, CONTEXT, () -> world.send(List.of(), CONTEXT)));
		}

		UndoHistory.Outcome outcome = history.undo(CONTEXT);

		assertTrue(outcome.success(), outcome.message());
		assertTrue(history.redo(CONTEXT).success());
	}

	@Test
	void oneUndoRevertsTheWholeRequestInReverseOrder() {
		fill(first, 0, 1, "dirt");
		fill(second, 0, 3, "stone");
		fill(second, 2, 5, "glass");

		UndoHistory.Outcome outcome = history.undo(CONTEXT);

		assertTrue(outcome.success(), outcome.message());
		assertEquals(List.of("dirt", "dirt", "air", "air", "air", "air"), world.row(0, 5));
		assertTrue(outcome.modelNote().contains("(0 0 0) to (5 0 0)"), outcome.modelNote());
	}

	@Test
	void undoNeverRestoresOverANewerOverlappingRequest() {
		fill(first, 0, 1, "dirt");
		fill(second, 1, 2, "stone");
		fill(first, 8, 9, "glass");

		UndoHistory.Outcome outcome = history.undo(CONTEXT);

		assertTrue(outcome.message().contains("tab 2"), outcome.message());
		assertEquals("air", world.at(8));
		assertEquals(List.of("dirt", "stone", "stone"), world.row(0, 2));
		// Reverting the blocker first unwinds everything without losing anyone's work.
		assertTrue(history.undo(CONTEXT).success());
		assertEquals(List.of("dirt", "dirt", "air"), world.row(0, 2));
		assertTrue(history.undo(CONTEXT).success());
		assertEquals(List.of("air", "air", "air"), world.row(0, 2));
	}

	@Test
	void interleavedRequestsThatDoNotOverlapStayIndependent() {
		fill(first, 0, 0, "dirt");
		fill(second, 5, 5, "stone");
		fill(first, 9, 9, "glass");

		assertTrue(history.undo(CONTEXT).success());

		assertEquals("air", world.at(0));
		assertEquals("stone", world.at(5));
		assertEquals("air", world.at(9));
	}

	@Test
	void redoRestoresTheLastUndoAndAnyNewEditDiscardsIt() {
		fill(first, 0, 1, "dirt");
		history.undo(CONTEXT);

		assertTrue(history.redo(CONTEXT).success());
		assertEquals(List.of("dirt", "dirt"), world.row(0, 1));
		assertTrue(history.undo(CONTEXT).success());

		fill(second, 5, 5, "stone");
		assertEquals("Nothing to redo.", history.redo(CONTEXT).message());
	}

	@Test
	void aPartlyCancelledUndoCanBeFinishedOrPutBack() {
		fill(first, 0, 0, "dirt");
		fill(first, 2, 2, "stone");
		world.commandsBeforeCancel = 1;

		UndoHistory.Outcome partial = history.undo(CONTEXT);

		assertFalse(partial.success());
		assertTrue(partial.message().contains("partly reverted"), partial.message());
		assertEquals(2, history.size());
		assertTrue(history.redo(CONTEXT).success());
		assertEquals(List.of("dirt", "air", "stone"), world.row(0, 2));

		world.commandsBeforeCancel = 1;
		history.undo(CONTEXT);
		assertTrue(history.undo(CONTEXT).success());
		assertEquals(List.of("air", "air", "air"), world.row(0, 2));
		assertEquals(0, history.size());
		// The retry must not have saved the half-reverted world as the thing to redo.
		assertTrue(history.redo(CONTEXT).success());
		assertEquals(List.of("dirt", "air", "stone"), world.row(0, 2));
	}

	@Test
	void undoRefusesWithoutChangingAnythingWhenTheAreaIsUnloaded() {
		fill(first, 0, 0, "dirt");
		world.unloaded = true;

		assertFalse(history.undo(CONTEXT).success());

		assertEquals("dirt", world.at(0));
		assertEquals(1, history.size());
	}

	@Test
	void historyThatFallsOffTheEndIsReportedNotSilentlySkipped() {
		for (int i = 0; i <= UndoHistory.MAX_EDITS; i++) {
			fill(first, i, i, "dirt");
		}

		UndoHistory.Outcome outcome = history.undo(CONTEXT);

		assertTrue(outcome.message().contains("no longer fit"), outcome.message());
		assertEquals("dirt", world.at(0));
	}

	@Test
	void commandRegionsCoverOnlyWhatCanBeReadFromTheCommand() {
		CommandRegions.Result known = CommandRegions.parse(List.of(
				"setblock 1 2 3 stone",
				"minecraft:fill 5 0 0 4 0 0 oak_planks replace dirt",
				"clone 0 0 0 1 1 1 10 0 0 replace move",
				"say done"));
		assertEquals(List.of(
				UndoHistory.Box.at(1, 2, 3),
				UndoHistory.Box.of(4, 0, 0, 5, 0, 0),
				UndoHistory.Box.of(10, 0, 0, 11, 1, 1),
				UndoHistory.Box.of(0, 0, 0, 1, 1, 1)), known.regions());

		for (String unknown : List.of(
				"setblock ~ ~ ~ stone",
				"fill ^ ^ ^1 0 0 0 stone",
				"clone from minecraft:the_nether 0 0 0 1 1 1 10 0 0",
				"clone 0 0 0 1 1 1 to minecraft:the_nether 10 0 0",
				"execute at @p run setblock 1 2 3 stone",
				"summon tnt 1 2 3")) {
			CommandRegions.Result result = CommandRegions.parse(List.of("setblock 1 2 3 stone", unknown));
			assertTrue(result.cannotUndo() != null && result.cannotUndo().contains(unknown), unknown);
		}
	}

	/** Places {@code block} from x1 to x2 along one row and returns the undo note. */
	private String fill(UndoHistory.Request request, int x1, int x2, String block) {
		AtomicBoolean done = new AtomicBoolean();
		String[] note = new String[1];
		UndoHistory.runAs(request, () -> note[0] = history.apply(
				"fill_box", List.of(UndoHistory.Box.of(x1, 0, 0, x2, 0, 0)), null, CONTEXT, () -> {
					for (int x = x1; x <= x2; x++) {
						world.blocks.put(new Pos(x, 0, 0), block);
					}
					done.set(true);
					return new CommandDispatcher.DispatchResult(1, 1, false, "");
				}).note());
		assertTrue(done.get());
		return note[0];
	}

	record Pos(int x, int y, int z) {}

	/** A world that understands the setblock and fill commands undo emits. */
	static final class FakeWorld implements UndoHistory.World {
		final Map<Pos, String> blocks = new HashMap<>();
		boolean unloaded;
		int largestCapture;
		int commandsBeforeCancel = -1;
		int commandsBeforePortal = -1;
		String dimension = "minecraft:overworld";

		String at(int x) {
			return blocks.getOrDefault(new Pos(x, 0, 0), "air");
		}

		List<String> row(int from, int to) {
			List<String> row = new ArrayList<>();
			for (int x = from; x <= to; x++) {
				row.add(at(x));
			}
			return row;
		}

		@Override
		public String dimension() {
			return dimension;
		}

		@Override
		public UndoHistory.Capture capture(List<UndoHistory.Box> boxes) {
			if (unloaded) {
				return UndoHistory.Capture.failed("chunk (0, 0) is not loaded");
			}
			List<UndoHistory.Snapshot> snapshots = new ArrayList<>();
			int total = 0;
			for (UndoHistory.Box box : boxes) {
				int[] voxels = new int[(int) box.volume()];
				List<String> palette = new ArrayList<>();
				int i = 0;
				for (int y = box.minY(); y <= box.maxY(); y++) {
					for (int z = box.minZ(); z <= box.maxZ(); z++) {
						for (int x = box.minX(); x <= box.maxX(); x++) {
							String block = blocks.getOrDefault(new Pos(x, y, z), "air");
							if (!palette.contains(block)) {
								palette.add(block);
							}
							voxels[i++] = palette.indexOf(block);
						}
					}
				}
				total += voxels.length;
				snapshots.add(new UndoHistory.Snapshot(box, palette.toArray(String[]::new), voxels, false));
			}
			largestCapture = Math.max(largestCapture, total);
			return new UndoHistory.Capture(snapshots, null);
		}

		CommandDispatcher.DispatchResult send(List<String> commands, ToolContext context) {
			return send(commands, context, dimension);
		}

		@Override
		public CommandDispatcher.DispatchResult send(List<String> commands, ToolContext context, String wanted) {
			int sent = 0;
			for (String command : commands) {
				if (sent == commandsBeforePortal) {
					commandsBeforePortal = -1;
					dimension = "minecraft:the_nether";
				}
				if (!wanted.equals(dimension)) {
					return new CommandDispatcher.DispatchResult(sent, commands.size(), true, "Changed dimension.");
				}
				if (sent == commandsBeforeCancel) {
					commandsBeforeCancel = -1;
					return new CommandDispatcher.DispatchResult(sent, commands.size(), true, "Disconnected.");
				}
				String[] w = command.split(" ");
				boolean fill = w[0].equals("fill");
				int end = fill ? 4 : 1;
				for (int y = num(w[2]); y <= num(w[end + 1]); y++) {
					for (int z = num(w[3]); z <= num(w[end + 2]); z++) {
						for (int x = num(w[1]); x <= num(w[end]); x++) {
							blocks.put(new Pos(x, y, z), w[w.length - 1]);
						}
					}
				}
				sent++;
			}
			return new CommandDispatcher.DispatchResult(sent, commands.size(), false, "");
		}

		private static int num(String s) {
			return Integer.parseInt(s);
		}
	}
}
