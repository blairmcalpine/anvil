package dev.anvil.core.permission;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Finds the command types a slash command would run, for permission rules. It errs towards reporting
 * more types, or "not certain", since missing one would let it run without asking.
 */
public final class CommandScanner {

	/** @param certain whether {@code types} is everything the command can run */
	public record Scan(List<String> types, boolean certain) {}

	private static final Pattern WORD = Pattern.compile("[a-z0-9_.:/-]+");
	private static final Map<String, String> ALIASES =
			Map.of("tp", "teleport", "xp", "experience", "tell", "msg", "w", "msg", "tm", "teammsg");

	private CommandScanner() {}

	/** The canonical form of a command word: no {@code minecraft:} namespace, vanilla aliases resolved. */
	public static String type(String word) {
		String lower = word.toLowerCase(Locale.ROOT);
		if (lower.startsWith("minecraft:")) {
			lower = lower.substring("minecraft:".length());
		}
		return ALIASES.getOrDefault(lower, lower);
	}

	public static Scan scan(String command) {
		// Mirrors how run_commands cleans a command before sending it: trim, then drop one slash.
		String text = command.trim();
		if (text.startsWith("/")) {
			text = text.substring(1).trim();
		}
		if (text.isEmpty()) {
			return new Scan(List.of(), true);
		}
		List<String> types = new ArrayList<>();
		String first = type(text.split("\\s+", 2)[0]);
		boolean certain = WORD.matcher(first).matches();
		if (certain) {
			types.add(first);
		}
		String lower = text.toLowerCase(Locale.ROOT);
		// Command blocks and click events carry further commands that no rule here would see.
		if (lower.indexOf('\n') >= 0 || lower.indexOf('\r') >= 0
				|| lower.contains("command_block") || lower.contains("run_command")) {
			certain = false;
		}
		String name = first.substring(first.lastIndexOf(':') + 1);
		if (name.equals("execute") || name.equals("return")) {
			certain &= scanNested(text, types);
		}
		return new Scan(List.copyOf(types), certain);
	}

	/**
	 * Every {@code run} counts, even one inside a quoted name. Only a full command parser could tell
	 * which one introduces the real command, but that one is always a word between spaces.
	 */
	private static boolean scanNested(String text, List<String> types) {
		String[] words = text.split("\\s+");
		boolean certain = true;
		for (int i = 1; i < words.length; i++) {
			// "execute summon" and "execute if function" act without a "run".
			if (words[i].equals("summon") || words[i].equals("function")) {
				types.add(words[i]);
			} else if (words[i].equals("run")) {
				String inner = i + 1 < words.length ? type(words[i + 1]) : "";
				if (WORD.matcher(inner).matches() && !inner.startsWith("/")) {
					types.add(inner);
				} else {
					certain = false;
				}
			}
		}
		return certain;
	}
}
