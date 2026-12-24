package dev.anvil.mod.bridge;

import dev.anvil.core.permission.CommandScanner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Which blocks a batch of raw commands will change, for undo. Only {@code fill}, {@code setblock},
 * and {@code clone} with absolute coordinates are understood.
 */
public final class CommandRegions {

	/** @param cannotUndo why the batch cannot be reverted, or {@code null} */
	public record Result(List<UndoHistory.Box> regions, String cannotUndo) {}

	/**
	 * Commands that cannot place or remove blocks. Undo only restores blocks, so these must not cut off
	 * the builds made before them.
	 */
	private static final Set<String> NO_BLOCK_CHANGE = Set.of(
			"say", "me", "msg", "teammsg", "title", "playsound", "stopsound", "particle", "locate", "list", "help",
			"seed", "time", "weather", "give", "clear", "gamemode", "defaultgamemode", "effect", "enchant",
			"experience", "teleport", "difficulty", "bossbar", "scoreboard", "team", "tag", "advancement", "recipe");
	private static final int MAX_QUOTED_CHARS = 60;

	private CommandRegions() {}

	/** @param commands as they will be sent, without the leading slash */
	public static Result parse(List<String> commands) {
		List<UndoHistory.Box> regions = new ArrayList<>();
		for (String command : commands) {
			String[] words = command.trim().split("\\s+");
			if (!addRegions(words, regions)) {
				String quoted = command.length() > MAX_QUOTED_CHARS
						? command.substring(0, MAX_QUOTED_CHARS) + "..."
						: command;
				return new Result(List.of(), "Anvil can't tell what '/" + quoted + "' changes");
			}
		}
		return new Result(List.copyOf(regions), null);
	}

	private static boolean addRegions(String[] words, List<UndoHistory.Box> out) {
		String type = CommandScanner.type(words[0]);
		return switch (type) {
			case "setblock" -> {
				int[] at = ints(words, 3);
				if (at == null || words.length < 5) {
					yield false;
				}
				out.add(UndoHistory.Box.at(at[0], at[1], at[2]));
				yield true;
			}
			case "fill" -> {
				int[] c = ints(words, 6);
				if (c == null || words.length < 8) {
					yield false;
				}
				out.add(UndoHistory.Box.of(c[0], c[1], c[2], c[3], c[4], c[5]));
				yield true;
			}
			case "clone" -> {
				int[] c = ints(words, 9);
				if (c == null) {
					yield false;
				}
				UndoHistory.Box source = UndoHistory.Box.of(c[0], c[1], c[2], c[3], c[4], c[5]);
				long maxX = (long) c[6] + source.maxX() - source.minX();
				long maxY = (long) c[7] + source.maxY() - source.minY();
				long maxZ = (long) c[8] + source.maxZ() - source.minZ();
				if (maxX > Integer.MAX_VALUE || maxY > Integer.MAX_VALUE || maxZ > Integer.MAX_VALUE) {
					yield false;
				}
				out.add(UndoHistory.Box.of(c[6], c[7], c[8], (int) maxX, (int) maxY, (int) maxZ));
				// "move" also empties the source.
				if (Arrays.asList(words).subList(10, words.length).contains("move")) {
					out.add(source);
				}
				yield true;
			}
			default -> NO_BLOCK_CHANGE.contains(type);
		};
	}

	/** The {@code count} words after the command as integers, or {@code null} if any is relative or missing. */
	private static int[] ints(String[] words, int count) {
		if (words.length <= count) {
			return null;
		}
		int[] values = new int[count];
		try {
			for (int i = 0; i < count; i++) {
				values[i] = Integer.parseInt(words[i + 1]);
			}
		} catch (NumberFormatException e) {
			return null;
		}
		return values;
	}
}
