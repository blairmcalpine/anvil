package dev.anvil.core.provider;

import java.util.List;
import java.util.Locale;

/**
 * How hard a model should think. {@link #DEFAULT} sends nothing of the player's choosing; the rest are
 * the vendors' own names, in ascending order.
 */
public enum Effort {
	DEFAULT("Default"),
	NONE("None"),
	MINIMAL("Minimal"),
	LOW("Low"),
	MEDIUM("Medium"),
	HIGH("High"),
	XHIGH("XHigh"),
	MAX("Max");

	private final String label;

	Effort(String label) {
		this.label = label;
	}

	public String label() {
		return label;
	}

	/** The name used in requests and in config. */
	public String id() {
		return name().toLowerCase(Locale.ROOT);
	}

	/** Anything unrecognized is the default, so a typo in config changes nothing. */
	public static Effort parse(String raw) {
		for (Effort effort : values()) {
			if (raw != null && effort.id().equals(raw.trim().toLowerCase(Locale.ROOT))) {
				return effort;
			}
		}
		return DEFAULT;
	}

	/**
	 * The closest supported level, looking upward first and then down, as in pi. With no known levels
	 * nothing but the default is safe to send.
	 */
	public static Effort clamp(Effort wanted, List<Effort> supported) {
		if (wanted == null || wanted == DEFAULT || supported == null || supported.isEmpty()) {
			return DEFAULT;
		}
		if (supported.contains(wanted)) {
			return wanted;
		}
		Effort[] all = values();
		for (int i = wanted.ordinal() + 1; i < all.length; i++) {
			if (supported.contains(all[i])) {
				return all[i];
			}
		}
		for (int i = wanted.ordinal() - 1; i > DEFAULT.ordinal(); i--) {
			if (supported.contains(all[i])) {
				return all[i];
			}
		}
		return DEFAULT;
	}
}
