package dev.anvil.mod.builder;

import java.util.List;
import java.util.Locale;

/**
 * Minimal wildcard glob matcher supporting {@code *} and {@code ?} for {@code hide} filters
 * (e.g. {@code "*_leaves"}, {@code "water"}, {@code "minecraft:*_glass*"}).
 */
public final class GlobMatcher {

	private GlobMatcher() {}

	public static boolean matchesAny(String blockId, List<String> globs) {
		if (globs == null || globs.isEmpty() || blockId == null) {
			return false;
		}
		String norm = stripNamespace(blockId.toLowerCase(Locale.ROOT));
		for (String raw : globs) {
			if (raw == null || raw.isBlank()) {
				continue;
			}
			String pattern = stripNamespace(raw.trim().toLowerCase(Locale.ROOT));
			if (matches(norm, pattern)) {
				return true;
			}
		}
		return false;
	}

	static boolean matches(String text, String pattern) {
		int ti = 0;
		int pi = 0;
		int starIdx = -1;
		int matchIdx = 0;

		while (ti < text.length()) {
			if (pi < pattern.length() && (pattern.charAt(pi) == '?' || pattern.charAt(pi) == text.charAt(ti))) {
				ti++;
				pi++;
			} else if (pi < pattern.length() && pattern.charAt(pi) == '*') {
				starIdx = pi;
				matchIdx = ti;
				pi++;
			} else if (starIdx != -1) {
				pi = starIdx + 1;
				matchIdx++;
				ti = matchIdx;
			} else {
				return false;
			}
		}
		while (pi < pattern.length() && pattern.charAt(pi) == '*') {
			pi++;
		}
		return pi == pattern.length();
	}

	private static String stripNamespace(String id) {
		return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
	}
}
