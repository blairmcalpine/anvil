package dev.anvil.mod.builder;

import java.util.Locale;
import java.util.Objects;

/**
 * Horizontal cardinal directions matching Minecraft's coordinate system:
 * {@code NORTH = -Z}, {@code SOUTH = +Z}, {@code EAST = +X}, {@code WEST = -X}.
 */
public enum Facing {
	NORTH("north", 0, -1),
	EAST("east", 1, 0),
	SOUTH("south", 0, 1),
	WEST("west", -1, 0);

	private final String id;
	private final int dx;
	private final int dz;

	Facing(String id, int dx, int dz) {
		this.id = id;
		this.dx = dx;
		this.dz = dz;
	}

	public String id() {
		return id;
	}

	public int dx() {
		return dx;
	}

	public int dz() {
		return dz;
	}

	public Facing opposite() {
		return rotateCw(2);
	}

	public Facing rotateCw(int quarterTurns) {
		int idx = Math.floorMod(ordinal() + quarterTurns, 4);
		return values()[idx];
	}

	public static Facing parse(String raw) {
		Objects.requireNonNull(raw, "facing must not be null");
		return switch (raw.trim().toLowerCase(Locale.ROOT)) {
			case "north", "n" -> NORTH;
			case "east", "e" -> EAST;
			case "south", "s" -> SOUTH;
			case "west", "w" -> WEST;
			default -> throw new IllegalArgumentException(
					"Invalid facing '" + raw + "'. Use north, east, south, or west."
			);
		};
	}
}
