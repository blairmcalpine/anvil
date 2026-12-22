package dev.anvil.mod.builder;

import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic builders for orientation-sensitive Minecraft block states.
 * Keeps stair, slab, log, and paired door quirks in pure Java instead of relying on the LLM.
 */
public final class BlockStateBuilder {

	private static final Pattern FACING_PROP = Pattern.compile("facing=(north|east|south|west)");
	private static final Pattern AXIS_PROP = Pattern.compile("axis=([xz])");

	private BlockStateBuilder() {}

	/**
	 * Minecraft stair rule: {@code facing} is the direction you walk UP toward (the tall side).
	 */
	public static String stair(String stairId, Facing facing, String half, String shape) {
		Objects.requireNonNull(stairId, "stairId must not be null");
		Objects.requireNonNull(facing, "facing must not be null");
		String base = stripProperties(stairId.trim());
		if (!base.endsWith("_stairs")) {
			throw new IllegalArgumentException("Expected a *_stairs block ID, got: '" + stairId + "'");
		}
		String h = (half == null || half.isBlank()) ? "bottom" : half.trim();
		String s = (shape == null || shape.isBlank()) ? "straight" : shape.trim();
		return base + "[facing=" + facing.id() + ",half=" + h + ",shape=" + s + "]";
	}

	public static String slab(String slabId, String type) {
		Objects.requireNonNull(slabId, "slabId must not be null");
		String base = stripProperties(slabId.trim());
		if (!base.endsWith("_slab")) {
			throw new IllegalArgumentException("Expected a *_slab block ID, got: '" + slabId + "'");
		}
		String t = (type == null || type.isBlank()) ? "bottom" : type.trim();
		return base + "[type=" + t + "]";
	}

	public static String log(String logId, String axis) {
		Objects.requireNonNull(logId, "logId must not be null");
		String base = stripProperties(logId.trim());
		return base + "[axis=" + (axis == null || axis.isBlank() ? "y" : axis.trim()) + "]";
	}

	/**
	 * Emits both halves of a Minecraft door as an atomic 2-command group so they are
	 * always placed in the same tick batch and never pop off from intermediate updates.
	 */
	public static List<String> doorPair(String doorId, int x, int y, int z, Facing facing) {
		Objects.requireNonNull(doorId, "doorId must not be null");
		Objects.requireNonNull(facing, "facing must not be null");
		String base = stripProperties(doorId.trim());
		if (!base.endsWith("_door")) {
			throw new IllegalArgumentException("Expected a *_door block ID, got: '" + doorId + "'");
		}
		String lower = base + "[facing=" + facing.id() + ",half=lower,hinge=left,open=false]";
		String upper = base + "[facing=" + facing.id() + ",half=upper,hinge=left,open=false]";
		return List.of(
				"setblock " + x + " " + y + " " + z + " " + lower,
				"setblock " + x + " " + (y + 1) + " " + z + " " + upper
		);
	}

	/**
	 * Rotates {@code facing=} and horizontal {@code axis=x|z} block state properties clockwise
	 * by {@code quarterTurns} steps.
	 */
	public static String rotateStateCw(String blockSpec, int quarterTurns) {
		int turns = Math.floorMod(quarterTurns, 4);
		if (turns == 0 || !blockSpec.contains("[")) {
			return blockSpec;
		}
		Matcher fm = FACING_PROP.matcher(blockSpec);
		StringBuilder sb = new StringBuilder();
		while (fm.find()) {
			Facing rotated = Facing.parse(fm.group(1)).rotateCw(turns);
			fm.appendReplacement(sb, "facing=" + rotated.id());
		}
		fm.appendTail(sb);
		String afterFacing = sb.toString();

		if (turns % 2 == 1) {
			Matcher am = AXIS_PROP.matcher(afterFacing);
			StringBuilder ab = new StringBuilder();
			while (am.find()) {
				String swapped = "x".equals(am.group(1)) ? "z" : "x";
				am.appendReplacement(ab, "axis=" + swapped);
			}
			am.appendTail(ab);
			return ab.toString();
		}
		return afterFacing;
	}

	public static String stripProperties(String blockSpec) {
		int idx = blockSpec.indexOf('[');
		return idx >= 0 ? blockSpec.substring(0, idx) : blockSpec;
	}

	public static Facing extractFacing(String blockSpec, Facing fallback) {
		if (blockSpec == null || !blockSpec.contains("[")) {
			return fallback;
		}
		Matcher m = FACING_PROP.matcher(blockSpec);
		return m.find() ? Facing.parse(m.group(1)) : fallback;
	}

	public static boolean isDoor(String blockSpec) {
		return stripProperties(blockSpec.trim()).endsWith("_door");
	}
}
