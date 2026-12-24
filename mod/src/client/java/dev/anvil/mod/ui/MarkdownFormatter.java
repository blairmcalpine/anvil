package dev.anvil.mod.ui;

/**
 * Converts common Markdown emitted by LLMs into Minecraft legacy ({@code §}) formatting codes
 * for display in {@link AnvilScreen}. Pure Java so it can be unit-tested without Minecraft.
 */
public final class MarkdownFormatter {

	private static final String RESET = "§r";
	private static final String BOLD = "§l";
	private static final String ITALIC = "§o";
	private static final String STRIKE = "§m";
	private static final String CODE_COLOR = "§b";
	private static final String CODE_BLOCK_COLOR = "§7";

	private MarkdownFormatter() {}

	/**
	 * Formats a Markdown string using Minecraft {@code §} codes.
	 * Preserves snake_case identifiers, leaves unmatched markers literal, and suppresses inline
	 * parsing inside inline code and fenced code blocks.
	 */
	public static String toMinecraft(String markdown) {
		if (markdown == null || markdown.isEmpty()) {
			return "";
		}
		String[] lines = markdown.split("\\r?\\n", -1);
		StringBuilder out = new StringBuilder(markdown.length() + 16);
		boolean inCodeBlock = false;
		boolean firstOut = true;

		for (String line : lines) {
			String trimmed = line.stripLeading();
			if (trimmed.startsWith("```")) {
				inCodeBlock = !inCodeBlock;
				continue;
			}
			if (!firstOut) {
				out.append('\n');
			}
			firstOut = false;

			if (inCodeBlock) {
				out.append(CODE_BLOCK_COLOR).append(line).append(RESET);
				continue;
			}

			int headingLevel = headingPrefixLength(trimmed);
			if (headingLevel > 0) {
				String headingBody = trimmed.substring(headingLevel);
				out.append(BOLD).append(formatInline(headingBody, true)).append(RESET);
				continue;
			}

			String bulletConverted = convertBullet(line);
			out.append(formatInline(bulletConverted, false));
		}
		return out.toString();
	}

	private static int headingPrefixLength(String trimmedLine) {
		int hashes = 0;
		while (hashes < trimmedLine.length() && hashes < 6 && trimmedLine.charAt(hashes) == '#') {
			hashes++;
		}
		if (hashes > 0 && hashes < trimmedLine.length() && trimmedLine.charAt(hashes) == ' ') {
			return hashes + 1;
		}
		return 0;
	}

	private static String convertBullet(String line) {
		int i = 0;
		while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
			i++;
		}
		if (i + 1 < line.length()) {
			char marker = line.charAt(i);
			char after = line.charAt(i + 1);
			if ((marker == '-' || marker == '*') && after == ' ') {
				return line.substring(0, i) + "• " + line.substring(i + 2);
			}
		}
		return line;
	}

	private static String formatInline(String line, boolean baseBold) {
		StringBuilder out = new StringBuilder(line.length() + 8);
		boolean bold = baseBold;
		boolean italic = false;
		boolean strike = false;
		int i = 0;
		int len = line.length();

		while (i < len) {
			char c = line.charAt(i);

			// Inline code span: `...`
			if (c == '`') {
				int close = line.indexOf('`', i + 1);
				if (close != -1) {
					out.append(CODE_COLOR).append(line, i + 1, close);
					appendActiveStyles(out, bold, italic, strike);
					i = close + 1;
					continue;
				}
			}

			// Bold + italic: ***...*** or ___...___
			if (matchesTriple(line, i, '*')) {
				int close = findClosingMarker(line, i + 3, "***", false);
				if (bold && italic) {
					bold = false;
					italic = false;
					appendActiveStyles(out, bold, italic, strike);
					i += 3;
					continue;
				} else if (close != -1) {
					bold = true;
					italic = true;
					appendActiveStyles(out, bold, italic, strike);
					i += 3;
					continue;
				}
			}

			// Strikethrough: ~~...~~
			if (matchesDouble(line, i, '~')) {
				int close = findClosingMarker(line, i + 2, "~~", false);
				if (strike) {
					strike = false;
					appendActiveStyles(out, bold, italic, strike);
					i += 2;
					continue;
				} else if (close != -1) {
					strike = true;
					appendActiveStyles(out, bold, italic, strike);
					i += 2;
					continue;
				}
			}

			// Bold: **...** or __...__
			if (matchesDouble(line, i, '*') || (matchesDouble(line, i, '_') && (bold || isWordBoundaryBefore(line, i)))) {
				String marker = c == '*' ? "**" : "__";
				boolean checkAfter = c == '_';
				if (bold && !baseBold) {
					if (!checkAfter || isWordBoundaryAfter(line, i + 2)) {
						bold = false;
						appendActiveStyles(out, bold, italic, strike);
						i += 2;
						continue;
					}
				} else if (findClosingMarker(line, i + 2, marker, checkAfter) != -1) {
					bold = true;
					appendActiveStyles(out, bold, italic, strike);
					i += 2;
					continue;
				}
			}

			// Italic: *...* or _..._
			if (c == '*' || c == '_') {
				boolean checkAfter = c == '_';
				if (italic && (!checkAfter || isWordBoundaryAfter(line, i + 1))) {
					italic = false;
					appendActiveStyles(out, bold, italic, strike);
					i++;
					continue;
				}
				if ((!checkAfter || isWordBoundaryBefore(line, i))
						&& findSingleClosing(line, i + 1, c, checkAfter) != -1) {
					italic = true;
					appendActiveStyles(out, bold, italic, strike);
					i++;
					continue;
				}
			}

			out.append(c);
			i++;
		}
		if (bold != baseBold || italic || strike) {
			out.append(RESET);
		}
		return out.toString();
	}

	private static boolean matchesDouble(String s, int i, char ch) {
		return i + 1 < s.length() && s.charAt(i) == ch && s.charAt(i + 1) == ch;
	}

	private static boolean matchesTriple(String s, int i, char ch) {
		return i + 2 < s.length() && s.charAt(i) == ch && s.charAt(i + 1) == ch && s.charAt(i + 2) == ch;
	}

	private static int findClosingMarker(String line, int start, String marker, boolean requireWordBoundaryAfter) {
		int idx = start;
		while (idx <= line.length() - marker.length()) {
			int found = line.indexOf(marker, idx);
			if (found == -1) {
				return -1;
			}
			if (found > start && (!requireWordBoundaryAfter || isWordBoundaryAfter(line, found + marker.length()))) {
				return found;
			}
			idx = found + 1;
		}
		return -1;
	}

	private static int findSingleClosing(String line, int start, char ch, boolean requireWordBoundaryAfter) {
		for (int idx = start; idx < line.length(); idx++) {
			if (line.charAt(idx) == ch) {
				// Avoid matching inside a double marker like **
				if (idx + 1 < line.length() && line.charAt(idx + 1) == ch) {
					idx++;
					continue;
				}
				if (idx > start && (!requireWordBoundaryAfter || isWordBoundaryAfter(line, idx + 1))) {
					return idx;
				}
			}
		}
		return -1;
	}

	private static boolean isWordBoundaryBefore(String line, int index) {
		return index == 0 || !Character.isLetterOrDigit(line.charAt(index - 1));
	}

	private static boolean isWordBoundaryAfter(String line, int indexAfter) {
		return indexAfter >= line.length() || !Character.isLetterOrDigit(line.charAt(indexAfter));
	}

	private static void appendActiveStyles(StringBuilder out, boolean bold, boolean italic, boolean strike) {
		out.append(RESET);
		if (bold) {
			out.append(BOLD);
		}
		if (italic) {
			out.append(ITALIC);
		}
		if (strike) {
			out.append(STRIKE);
		}
	}
}
