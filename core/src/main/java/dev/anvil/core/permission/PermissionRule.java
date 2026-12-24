package dev.anvil.core.permission;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One entry of the player's rule list, after opencode's: {@code tool} and {@code pattern} are
 * wildcards ({@code *}, {@code ?}). For {@code run_commands} the pattern matches a command type such
 * as {@code fill}; other tools only have the resource {@code *}.
 */
public record PermissionRule(String tool, String pattern, PermissionDecision decision) {

	public static final String COMMANDS_TOOL = "run_commands";

	public PermissionRule {
		Objects.requireNonNull(tool, "tool must not be null");
		Objects.requireNonNull(pattern, "pattern must not be null");
		Objects.requireNonNull(decision, "decision must not be null");
	}

	boolean appliesTo(String toolName) {
		return wildcard(toolName, tool);
	}

	boolean matches(String toolName, String resource) {
		String wanted = pattern;
		// So a hand-written "/tp" means the same command as "teleport".
		if (toolName.equals(COMMANDS_TOOL) && !wanted.equals("*")) {
			String word = wanted.strip();
			wanted = CommandScanner.type(word.startsWith("/") ? word.substring(1) : word);
		}
		if (!appliesTo(toolName)) {
			return false;
		}
		// A DENY also covers plugin copies of a command, such as essentials:ban.
		return wildcard(resource, wanted) || decision == PermissionDecision.DENY
				&& wildcard(resource.substring(resource.lastIndexOf(':') + 1), wanted);
	}

	private static boolean wildcard(String input, String pattern) {
		StringBuilder regex = new StringBuilder();
		for (char c : pattern.toCharArray()) {
			regex.append(c == '*' ? ".*" : c == '?' ? "." : Pattern.quote(String.valueOf(c)));
		}
		return Pattern.compile(regex.toString(), Pattern.DOTALL).matcher(input).matches();
	}
}
