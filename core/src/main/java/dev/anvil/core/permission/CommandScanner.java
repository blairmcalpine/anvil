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
	 * Every {@code run} counts, because a score holder or objective can also be called "run" and
	 * only a full command parser could tell which one introduces the real command.
	 */
	private static boolean scanNested(String text, List<String> types) {
		List<String> words = words(text);
		if (words == null) {
			return false;
		}
		boolean certain = true;
		for (int i = 1; i < words.size(); i++) {
			String word = words.get(i);
			// "execute summon" and "execute if function" act without a "run".
			if (word.equals("summon") || word.equals("function")) {
				types.add(word);
			} else if (word.equals("run")) {
				String inner = i + 1 < words.size() ? type(words.get(i + 1)) : "";
				if (WORD.matcher(inner).matches() && !inner.startsWith("/")) {
					types.add(inner);
				} else {
					certain = false;
				}
			}
		}
		return certain;
	}

	/** Splits on spaces outside quotes and brackets, or returns {@code null} if those do not balance. */
	private static List<String> words(String text) {
		List<String> words = new ArrayList<>();
		StringBuilder word = new StringBuilder();
		int depth = 0;
		char quote = 0;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (quote != 0) {
				if (c == '\\' && i + 1 < text.length()) {
					word.append(c).append(text.charAt(++i));
					continue;
				}
				quote = c == quote ? 0 : quote;
			} else if ((c == '"' || c == '\'') && (depth > 0 || word.isEmpty())) {
				quote = c;
			} else if (c == '[' || c == '{') {
				depth++;
			} else if (c == ']' || c == '}') {
				if (--depth < 0) {
					return null;
				}
			} else if (Character.isWhitespace(c) && depth == 0) {
				if (!word.isEmpty()) {
					words.add(word.toString());
					word.setLength(0);
				}
				continue;
			}
			word.append(c);
		}
		if (!word.isEmpty()) {
			words.add(word.toString());
		}
		return depth == 0 && quote == 0 ? words : null;
	}
}
