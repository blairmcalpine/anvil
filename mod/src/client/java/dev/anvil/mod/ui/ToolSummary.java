package dev.anvil.mod.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import dev.anvil.core.tool.ToolResult;

import java.util.Set;

/** The few words a collapsed tool row says about a call to a known tool. */
public final class ToolSummary {

	/** Tools that only look, so a run of them can share one row. */
	private static final Set<String> READ_ONLY = Set.of(
			"find_ground",
			"get_block_at",
			"get_inventory",
			"get_player_state",
			"get_recent_chat",
			"get_target_info",
			"read_region",
			"render_camera",
			"render_region",
			"scan_nearby_blocks",
			"scan_nearby_entities",
			"web_fetch");

	private static final int MAX_CHARS = 60;

	private ToolSummary() {}

	public static boolean isReadOnly(String toolName) {
		return READ_ONLY.contains(toolName);
	}

	/** From the arguments, so a running call already says what it is doing. */
	public static String ofCall(String toolName, JsonObject args) {
		if (args == null) {
			return "";
		}
		try {
			String summary = switch (toolName) {
				case "fill_box" -> fill(args);
				case "clone_region" -> blocks(boxVolume(args), !"replace".equals(text(args, "mode", "replace")));
				case "write_region" -> blocks(args.has("blocks")
						? args.getAsJsonArray("blocks").size()
						: args.getAsJsonArray("voxels").size(), false);
				case "build_blueprint" -> blocks(placedCharacters(args.getAsJsonArray("layers")), false);
				case "run_commands" -> commands(args.getAsJsonArray("commands"));
				case "web_fetch" -> text(args, "url", "");
				case "send_chat" -> text(args, "message", "");
				default -> "";
			};
			return summary.isEmpty() ? clip(TranscriptLayout.argSummary(args.toString())) : clip(summary);
		} catch (RuntimeException e) {
			// The model can send arguments of any shape, and the tool will report what is wrong with them.
			return "";
		}
	}

	/** What the finished call found or why it failed, or {@code fallback} when the arguments say it best. */
	public static String ofResult(String toolName, ToolResult result, String fallback) {
		if (result.isError()) {
			return clip(result.text().strip().lines().findFirst().orElse(fallback));
		}
		try {
			JsonElement parsed = JsonParser.parseString(result.text());
			if (!parsed.isJsonObject()) {
				return fallback;
			}
			JsonObject out = parsed.getAsJsonObject();
			String summary = switch (toolName) {
				case "get_block_at" -> shortId(text(out, "block", "")) + " at " + position(out);
				case "get_target_info" -> target(out);
				case "get_player_state" -> "at " + position(out);
				case "get_inventory" -> count(size(out, "hotbar") + size(out, "main") + size(out, "armor"), "stack");
				case "get_recent_chat" -> count(out.get("count").getAsInt(), "message");
				case "scan_nearby_blocks" -> count(out.get("totalMatches").getAsInt(), "block") + " found";
				case "scan_nearby_entities" -> count(out.get("totalNearby").getAsInt(), "entity", "entities");
				case "read_region" -> readRegionSummary(out);
				case "find_ground" -> "surface y=" + out.get("medianSurfaceY").getAsInt()
						+ (out.get("isFlat").getAsBoolean() ? ", flat" : ", uneven");
				default -> "";
			};
			return summary.isEmpty() ? fallback : clip(summary);
		} catch (JsonParseException e) {
			return fallback;
		} catch (RuntimeException e) {
			// A result that does not have the expected fields.
			return fallback;
		}
	}

	private static String fill(JsonObject args) {
		long volume = boxVolume(args);
		String mode = text(args, "mode", "replace");
		if ("outline".equals(mode)) {
			long inner = Math.max(0, side(args, "x") - 2) * Math.max(0, side(args, "y") - 2)
					* Math.max(0, side(args, "z") - 2);
			volume -= inner;
		}
		boolean upTo = "keep".equals(mode) || !text(args, "replaceFilter", "").isEmpty();
		return blocks(volume, upTo) + " · " + shortId(text(args, "block", "?"));
	}

	private static long side(JsonObject args, String axis) {
		return Math.abs(args.get(axis + "2").getAsLong() - args.get(axis + "1").getAsLong()) + 1;
	}

	private static long boxVolume(JsonObject args) {
		return side(args, "x") * side(args, "y") * side(args, "z");
	}

	private static long placedCharacters(JsonArray layers) {
		long placed = 0;
		for (JsonElement layer : layers) {
			for (JsonElement row : layer.getAsJsonArray()) {
				placed += row.getAsString().chars().filter(c -> c != ' ').count();
			}
		}
		return placed;
	}

	private static String commands(JsonArray commands) {
		return commands.size() == 1 ? commands.get(0).getAsString() : count(commands.size(), "command");
	}

	private static String blocks(long count, boolean upTo) {
		return (upTo ? "up to " : "") + count(count, "block");
	}

	private static String count(long count, String noun) {
		return count(count, noun, noun + "s");
	}

	private static String count(long count, String singular, String plural) {
		return count + " " + (count == 1 ? singular : plural);
	}

	private static String readRegionSummary(JsonObject out) {
		if (out.has("volume")) {
			long volume = out.get("volume").getAsLong();
			int runCount = out.has("runs") ? out.getAsJsonArray("runs").size() : 0;
			return runCount > 0 ? blocks(volume, false) + " read (" + count(runCount, "run") + ")" : blocks(volume, false) + " read";
		}
		if (out.has("runs")) {
			long total = 0;
			for (JsonElement elem : out.getAsJsonArray("runs")) {
				total += elem.getAsJsonArray().get(1).getAsLong();
			}
			return blocks(total, false) + " read";
		}
		return blocks(out.getAsJsonArray("voxels").size(), false) + " read";
	}

	private static String target(JsonObject out) {
		return switch (text(out, "type", "")) {
			case "block" -> shortId(text(out, "block", "")) + " at " + position(out);
			case "entity" -> text(out, "name", "entity");
			default -> "nothing targeted";
		};
	}

	private static String position(JsonObject out) {
		return coordinate(out, "x") + ", " + coordinate(out, "y") + ", " + coordinate(out, "z");
	}

	private static long coordinate(JsonObject out, String axis) {
		return (long) Math.floor(out.get(axis).getAsDouble());
	}

	private static int size(JsonObject out, String key) {
		return out.has(key) ? out.getAsJsonArray(key).size() : 0;
	}

	private static String text(JsonObject object, String key, String fallback) {
		return object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : fallback;
	}

	private static String shortId(String block) {
		return block.startsWith("minecraft:") ? block.substring("minecraft:".length()) : block;
	}

	private static String clip(String summary) {
		String flat = summary.replaceAll("\\s+", " ");
		return flat.length() <= MAX_CHARS ? flat : flat.substring(0, MAX_CHARS - 1) + "…";
	}
}
