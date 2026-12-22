package dev.anvil.mod.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.bridge.ChatHistory;
import dev.anvil.mod.bridge.CommandDispatcher;
import dev.anvil.mod.bridge.UndoHistory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static dev.anvil.mod.tools.ToolSupport.checkedBoxVolume;
import static dev.anvil.mod.tools.ToolSupport.objectSchema;
import static dev.anvil.mod.tools.ToolSupport.optionalInt;
import static dev.anvil.mod.tools.ToolSupport.optionalString;
import static dev.anvil.mod.tools.ToolSupport.property;
import static dev.anvil.mod.tools.ToolSupport.rejectNewlines;
import static dev.anvil.mod.tools.ToolSupport.requireFiniteDouble;
import static dev.anvil.mod.tools.ToolSupport.requireInt;
import static dev.anvil.mod.tools.ToolSupport.requireNonBlankString;
import static dev.anvil.mod.tools.ToolSupport.stripLeadingSlash;

/**
 * Non-intrusive collaboration tools that operate alongside the player
 * without hijacking the player's camera, hotbar, or movement:
 * <ul>
 *   <li>{@code get_recent_chat} — inspect recent chat and command output feedback</li>
 *   <li>{@code run_commands} — execute a batch of slash commands in one turn</li>
 *   <li>{@code write_region} — lossless bulk world-edit mirror of {@code read_region}</li>
 *   <li>{@code fill_box} — ergonomic {@code /fill} wrapper (replace/hollow/outline/destroy/keep)</li>
 *   <li>{@code clone_region} — copy/paste an existing box via {@code /clone}</li>
 *   <li>{@code summon_entity} — spawn mobs, items, boats, armor stands, etc.</li>
 *   <li>{@code give_item} — grant items via {@code /give}</li>
 *   <li>{@code set_time_and_weather} — adjust world time and weather</li>
 * </ul>
 */
final class WorldEditTools {

	private static final int DEFAULT_CHAT_LIMIT = 30;
	private static final int MAX_CHAT_LIMIT = 100;
	private static final int MAX_BATCH_COMMANDS = 100;
	private static final int MAX_COMPILED_COMMANDS = 256;
	private static final int MAX_REGION_VOLUME = 4_096;
	private static final int MAX_FILL_VOLUME = 32_768;
	private static final int MAX_SPARSE_BLOCKS = 256;

	private static final Set<String> FILL_MODES = Set.of("replace", "hollow", "outline", "destroy", "keep");
	private static final Set<String> CLONE_MODES = Set.of("replace", "masked", "filtered");
	private static final Set<String> WEATHER_MODES = Set.of("clear", "rain", "thunder");
	private static final Set<String> TIME_KEYWORDS = Set.of("day", "noon", "night", "midnight");

	private static final Pattern SAFE_RESOURCE_LOCATION = Pattern.compile(
			"([a-z0-9_.-]+:)?[a-z0-9_./-]+"
	);
	private static final Pattern SAFE_BLOCK_SPEC = Pattern.compile(
			"([a-z0-9_.-]+:)?[a-z0-9_./-]+(\\[[a-z0-9_.,=:-]+\\])?"
	);
	private static final Pattern SAFE_TARGET = Pattern.compile(
			"@[apresn](\\[[^\\s\\r\\n\\]]+\\])?|[A-Za-z0-9_]{1,16}"
	);

	private WorldEditTools() {}

	static void registerAll(ToolRegistry registry) {
		registry
				.register(getRecentChatTool())
				.register(runCommandsTool())
				.register(writeRegionTool())
				.register(fillBoxTool())
				.register(cloneRegionTool())
				.register(summonEntityTool())
				.register(giveItemTool())
				.register(setTimeAndWeatherTool());
	}

	private static Tool getRecentChatTool() {
		return new Tool() {
			@Override
			public String name() {
				return "get_recent_chat";
			}

			@Override
			public String description() {
				return "Read recent in-game chat and server/command feedback messages. "
						+ "Use this after running commands to inspect results or errors.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("limit", property("integer", "Maximum number of recent messages to return (1 to 100, default 30)."));
				props.add("filter", property("string", "Optional case-insensitive substring filter."));
				return objectSchema(props);
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int limit = optionalInt(arguments, "limit", DEFAULT_CHAT_LIMIT, 1, MAX_CHAT_LIMIT);
				String filter = optionalString(arguments, "filter", "");
				List<ChatHistory.Entry> entries = ChatHistory.recent(limit, filter);

				JsonArray arr = new JsonArray();
				for (ChatHistory.Entry entry : entries) {
					JsonObject obj = new JsonObject();
					obj.addProperty("source", entry.source());
					obj.addProperty("text", entry.text());
					obj.addProperty("time", entry.timestamp().toString());
					arr.add(obj);
				}

				JsonObject out = new JsonObject();
				out.addProperty("count", entries.size());
				out.add("messages", arr);
				return ToolResult.ok(out.toString());
			}
		};
	}

	private static Tool runCommandsTool() {
		return new Tool() {
			@Override
			public String name() {
				return "run_commands";
			}

			@Override
			public String description() {
				return "Execute a batch of Minecraft slash commands sequentially (without leading slashes, max 100). "
						+ "Ideal for building structures with /fill, /setblock, and /clone in a single turn.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject commands = new JsonObject();
				commands.addProperty("type", "array");
				commands.addProperty("description", "Ordered list of commands to dispatch (without leading '/').");
				JsonObject items = new JsonObject();
				items.addProperty("type", "string");
				commands.add("items", items);

				JsonObject props = new JsonObject();
				props.add("commands", commands);
				return objectSchema(props, "commands");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.COMMAND;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				if (arguments == null || !arguments.has("commands") || !arguments.get("commands").isJsonArray()) {
					throw new IllegalArgumentException("Missing required array argument: 'commands'");
				}
				JsonArray raw = arguments.getAsJsonArray("commands");
				if (raw.isEmpty()) {
					return ToolResult.error("No commands provided.");
				}
				if (raw.size() > MAX_BATCH_COMMANDS) {
					return ToolResult.error("Too many commands (" + raw.size() + "). Max is " + MAX_BATCH_COMMANDS + ".");
				}

				List<String> commands = new ArrayList<>(raw.size());
				for (JsonElement elem : raw) {
					if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
						throw new IllegalArgumentException("Each entry in 'commands' must be a string");
					}
					String cmd = stripLeadingSlash(elem.getAsString());
					if (!cmd.isEmpty()) {
						rejectNewlines(cmd, "commands");
						commands.add(cmd);
					}
				}
				if (commands.isEmpty()) {
					return ToolResult.error("All provided commands were blank.");
				}

				return dispatchCommands(commands, context);
			}
		};
	}

	private static Tool writeRegionTool() {
		return new Tool() {
			@Override
			public String name() {
				return "write_region";
			}

			@Override
			public String description() {
				return "Bulk-place blocks in the world without moving the player, compiling runs into /fill and /setblock. "
						+ "Accepts either palette mode ({min:[x,y,z], max:[x,y,z], palette:[...], voxels:[...]} matching read_region) "
						+ "or sparse mode ({blocks:[{x,y,z,block}]}). Emits at most 256 commands per call.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();

				JsonObject intArray = new JsonObject();
				intArray.addProperty("type", "array");
				JsonObject intItem = new JsonObject();
				intItem.addProperty("type", "integer");
				intArray.add("items", intItem);
				intArray.addProperty("minItems", 3);
				intArray.addProperty("maxItems", 3);

				JsonObject voxelsArray = new JsonObject();
				voxelsArray.addProperty("type", "array");
				voxelsArray.add("items", intItem.deepCopy());

				JsonObject strArray = new JsonObject();
				strArray.addProperty("type", "array");
				JsonObject strItem = new JsonObject();
				strItem.addProperty("type", "string");
				strArray.add("items", strItem);

				JsonObject blockProps = new JsonObject();
				blockProps.add("x", property("integer", "Block X coordinate."));
				blockProps.add("y", property("integer", "Block Y coordinate."));
				blockProps.add("z", property("integer", "Block Z coordinate."));
				blockProps.add("block", property("string", "Block ID with optional state, e.g. 'oak_planks' or 'oak_stairs[facing=north]'."));
				JsonObject blockEntry = objectSchema(blockProps, "x", "y", "z", "block");

				JsonObject blocksArr = new JsonObject();
				blocksArr.addProperty("type", "array");
				blocksArr.addProperty("description", "Sparse list of individual blocks to place (max 256).");
				blocksArr.add("items", blockEntry);

				props.add("min", intArray);
				props.add("max", intArray.deepCopy());
				props.add("palette", strArray);
				props.add("voxels", voxelsArray);
				props.add("blocks", blocksArr);
				return objectSchema(props);
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.COMMAND;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				if (arguments == null) {
					return ToolResult.error("Missing arguments for write_region.");
				}
				boolean hasSparse = arguments.has("blocks");
				boolean hasPalette = arguments.has("min") || arguments.has("max")
						|| arguments.has("palette") || arguments.has("voxels");
				if (hasSparse && hasPalette) {
					return ToolResult.error(
							"Provide either sparse 'blocks' OR palette fields ('min', 'max', 'palette', 'voxels'), not both."
					);
				}

				List<String> commands;
				String undoWarning = "";
				if (hasSparse) {
					JsonArray sparseBlocks = requireArray(arguments, "blocks");
					commands = compileSparseBlocks(sparseBlocks);
					if (!commands.isEmpty()) {
						undoWarning = captureSparseBounds(sparseBlocks).warning();
					}
				} else if (arguments.has("min") && arguments.has("max")
						&& arguments.has("palette") && arguments.has("voxels")) {
					commands = compilePaletteRegion(arguments);
					if (!commands.isEmpty()) {
						int[] min = readVec3(arguments, "min");
						int[] max = readVec3(arguments, "max");
						undoWarning = UndoHistory.capture(
								"write_region", min[0], min[1], min[2], max[0], max[1], max[2]
						).warning();
					}
				} else {
					return ToolResult.error(
							"Provide either sparse 'blocks' array or palette fields ('min', 'max', 'palette', 'voxels')."
					);
				}

				if (commands.isEmpty()) {
					return ToolResult.ok("No blocks to place.");
				}
				return dispatchCommands(commands, context, undoWarning);
			}
		};
	}

	private static Tool fillBoxTool() {
		return new Tool() {
			@Override
			public String name() {
				return "fill_box";
			}

			@Override
			public String description() {
				return "Fill an inclusive box [x1..x2, y1..y2, z1..z2] with a block (max 32768 blocks) via /fill. "
						+ "Supports mode: replace (default), hollow, outline, destroy, or keep.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("x1", property("integer", "First corner X."));
				props.add("y1", property("integer", "First corner Y."));
				props.add("z1", property("integer", "First corner Z."));
				props.add("x2", property("integer", "Opposite corner X."));
				props.add("y2", property("integer", "Opposite corner Y."));
				props.add("z2", property("integer", "Opposite corner Z."));
				props.add("block", property("string", "Block ID with optional state, e.g. 'oak_planks' or 'glass'."));
				props.add("mode", property("string", "Optional fill mode: replace, hollow, outline, destroy, or keep."));
				props.add("replaceFilter", property("string", "Optional block ID to replace (only valid when mode is 'replace')."));
				return objectSchema(props, "x1", "y1", "z1", "x2", "y2", "z2", "block");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.COMMAND;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int x1 = requireInt(arguments, "x1");
				int y1 = requireInt(arguments, "y1");
				int z1 = requireInt(arguments, "z1");
				int x2 = requireInt(arguments, "x2");
				int y2 = requireInt(arguments, "y2");
				int z2 = requireInt(arguments, "z2");
				checkedBoxVolume(x1, y1, z1, x2, y2, z2, MAX_FILL_VOLUME);

				String block = validateBlockSpec(requireNonBlankString(arguments, "block"), "block");
				String mode = optionalString(arguments, "mode", "replace").toLowerCase(Locale.ROOT);
				if (!FILL_MODES.contains(mode)) {
					throw new IllegalArgumentException("Invalid fill mode '" + mode + "'. Use: " + FILL_MODES);
				}

				String replaceFilter = optionalString(arguments, "replaceFilter", "");
				StringBuilder cmd = new StringBuilder("fill ")
						.append(x1).append(' ').append(y1).append(' ').append(z1).append(' ')
						.append(x2).append(' ').append(y2).append(' ').append(z2).append(' ')
						.append(block).append(' ').append(mode);
				if (!replaceFilter.isEmpty()) {
					if (!"replace".equals(mode)) {
						throw new IllegalArgumentException("'replaceFilter' can only be used with mode 'replace'");
					}
					cmd.append(' ').append(validateBlockSpec(replaceFilter, "replaceFilter"));
				}

				UndoHistory.CaptureOutcome cap = UndoHistory.capture("fill_box", x1, y1, z1, x2, y2, z2);
				return dispatchCommands(List.of(cmd.toString()), context, cap.warning());
			}
		};
	}

	private static Tool cloneRegionTool() {
		return new Tool() {
			@Override
			public String name() {
				return "clone_region";
			}

			@Override
			public String description() {
				return "Copy an inclusive box [x1..x2, y1..y2, z1..z2] to destination minimum corner (destX, destY, destZ) via /clone.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("x1", property("integer", "Source corner X."));
				props.add("y1", property("integer", "Source corner Y."));
				props.add("z1", property("integer", "Source corner Z."));
				props.add("x2", property("integer", "Opposite source corner X."));
				props.add("y2", property("integer", "Opposite source corner Y."));
				props.add("z2", property("integer", "Opposite source corner Z."));
				props.add("destX", property("integer", "Destination minimum X."));
				props.add("destY", property("integer", "Destination minimum Y."));
				props.add("destZ", property("integer", "Destination minimum Z."));
				props.add("mode", property("string", "Optional mask mode: replace (default), masked, or filtered."));
				props.add("filter", property("string", "Block ID filter (required when mode is 'filtered')."));
				return objectSchema(props, "x1", "y1", "z1", "x2", "y2", "z2", "destX", "destY", "destZ");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.COMMAND;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int x1 = requireInt(arguments, "x1");
				int y1 = requireInt(arguments, "y1");
				int z1 = requireInt(arguments, "z1");
				int x2 = requireInt(arguments, "x2");
				int y2 = requireInt(arguments, "y2");
				int z2 = requireInt(arguments, "z2");
				checkedBoxVolume(x1, y1, z1, x2, y2, z2, MAX_FILL_VOLUME);

				int dx = requireInt(arguments, "destX");
				int dy = requireInt(arguments, "destY");
				int dz = requireInt(arguments, "destZ");
				String mode = optionalString(arguments, "mode", "replace").toLowerCase(Locale.ROOT);
				if (!CLONE_MODES.contains(mode)) {
					throw new IllegalArgumentException("Invalid clone mode '" + mode + "'. Use: " + CLONE_MODES);
				}

				String filter = optionalString(arguments, "filter", "");
				StringBuilder cmd = new StringBuilder("clone ")
						.append(x1).append(' ').append(y1).append(' ').append(z1).append(' ')
						.append(x2).append(' ').append(y2).append(' ').append(z2).append(' ')
						.append(dx).append(' ').append(dy).append(' ').append(dz).append(' ')
						.append(mode);
				if ("filtered".equals(mode)) {
					if (filter.isEmpty()) {
						throw new IllegalArgumentException("'filter' is required when clone mode is 'filtered'");
					}
					cmd.append(' ').append(validateBlockSpec(filter, "filter"));
				} else if (!filter.isEmpty()) {
					throw new IllegalArgumentException("'filter' can only be used with clone mode 'filtered'");
				}
				long destMaxXLong = (long) dx + Math.abs((long) x2 - x1);
				long destMaxYLong = (long) dy + Math.abs((long) y2 - y1);
				long destMaxZLong = (long) dz + Math.abs((long) z2 - z1);
				String undoNote;
				if (destMaxXLong > Integer.MAX_VALUE || destMaxYLong > Integer.MAX_VALUE || destMaxZLong > Integer.MAX_VALUE) {
					undoNote = "Undo snapshot skipped: destination coordinates overflow integer bounds.";
				} else {
					undoNote = UndoHistory.capture(
							"clone_region", dx, dy, dz, (int) destMaxXLong, (int) destMaxYLong, (int) destMaxZLong
					).warning();
				}
				return dispatchCommands(List.of(cmd.toString()), context, undoNote);
			}
		};
	}

	private static Tool summonEntityTool() {
		return new Tool() {
			@Override
			public String name() {
				return "summon_entity";
			}

			@Override
			public String description() {
				return "Summon an entity at (x, y, z) via /summon (optional SNBT compound string).";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("entityType", property("string", "Entity ID, e.g. 'cow', 'villager', 'armor_stand'."));
				props.add("x", property("number", "World X coordinate."));
				props.add("y", property("number", "World Y coordinate."));
				props.add("z", property("number", "World Z coordinate."));
				props.add("nbt", property("string", "Optional SNBT compound string, e.g. '{CustomName:\"\\\"Bob\\\"\"}'."));
				return objectSchema(props, "entityType", "x", "y", "z");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.COMMAND;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				String entityType = validateResourceLocation(requireNonBlankString(arguments, "entityType"), "entityType");
				double x = requireFiniteDouble(arguments, "x");
				double y = requireFiniteDouble(arguments, "y");
				double z = requireFiniteDouble(arguments, "z");
				String nbt = optionalString(arguments, "nbt", "");

				StringBuilder cmd = new StringBuilder("summon ")
						.append(entityType).append(' ')
						.append(formatPlainDouble(x)).append(' ')
						.append(formatPlainDouble(y)).append(' ')
						.append(formatPlainDouble(z));
				if (!nbt.isEmpty()) {
					rejectNewlines(nbt, "nbt");
					if (!nbt.startsWith("{") || !nbt.endsWith("}")) {
						throw new IllegalArgumentException("Argument 'nbt' must be an SNBT compound starting with '{' and ending with '}'");
					}
					cmd.append(' ').append(nbt);
				}
				return dispatchCommands(List.of(cmd.toString()), context);
			}
		};
	}

	private static Tool giveItemTool() {
		return new Tool() {
			@Override
			public String name() {
				return "give_item";
			}

			@Override
			public String description() {
				return "Give items to a player or target selector via /give.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("item", property("string", "Item ID, e.g. 'oak_planks' or 'diamond_pickaxe'."));
				props.add("count", property("integer", "Stack count (1 to 6400, default 1)."));
				props.add("target", property("string", "Target player or selector (default '@s')."));
				return objectSchema(props, "item");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.COMMAND;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				String item = validateResourceLocation(requireNonBlankString(arguments, "item"), "item");
				int count = optionalInt(arguments, "count", 1, 1, 6_400);
				String target = optionalString(arguments, "target", "@s");
				if (!isValidTarget(target)) {
					throw new IllegalArgumentException("Invalid target selector: '" + target + "'");
				}
				return dispatchCommands(List.of("give " + target + " " + item + " " + count), context);
			}
		};
	}

	private static Tool setTimeAndWeatherTool() {
		return new Tool() {
			@Override
			public String name() {
				return "set_time_and_weather";
			}

			@Override
			public String description() {
				return "Set world time (e.g. 'day', 'noon', 'night', 'midnight', or ticks) and/or weather ('clear', 'rain', 'thunder').";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("time", property("string", "Optional time keyword ('day', 'noon', 'night', 'midnight') or non-negative integer tick value."));
				props.add("weather", property("string", "Optional weather: 'clear', 'rain', or 'thunder'."));
				return objectSchema(props);
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.COMMAND;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				String time = optionalString(arguments, "time", "").toLowerCase(Locale.ROOT);
				String weather = optionalString(arguments, "weather", "").toLowerCase(Locale.ROOT);
				List<String> commands = new ArrayList<>(2);
				if (!time.isEmpty()) {
					if (!TIME_KEYWORDS.contains(time)) {
						try {
							int ticks = Integer.parseInt(time);
							if (ticks < 0) {
								throw new IllegalArgumentException("Time ticks must be non-negative: " + ticks);
							}
						} catch (NumberFormatException e) {
							throw new IllegalArgumentException(
									"Invalid time '" + time + "'. Use day/noon/night/midnight or non-negative integer ticks.",
									e
							);
						}
					}
					commands.add("time set " + time);
				}
				if (!weather.isEmpty()) {
					if (!WEATHER_MODES.contains(weather)) {
						throw new IllegalArgumentException("Invalid weather '" + weather + "'. Use: " + WEATHER_MODES);
					}
					commands.add("weather " + weather);
				}
				if (commands.isEmpty()) {
					return ToolResult.error("Specify at least one of 'time' or 'weather'.");
				}
				return dispatchCommands(commands, context);
			}
		};
	}

	private static List<String> compileSparseBlocks(JsonArray blocks) {
		if (blocks.size() > MAX_SPARSE_BLOCKS) {
			throw new IllegalArgumentException("Sparse block list exceeds max " + MAX_SPARSE_BLOCKS + " entries");
		}
		List<String> commands = new ArrayList<>(blocks.size());
		for (JsonElement elem : blocks) {
			if (!elem.isJsonObject()) {
				throw new IllegalArgumentException("Each entry in 'blocks' must be an object");
			}
			JsonObject obj = elem.getAsJsonObject();
			int x = requireInt(obj, "x");
			int y = requireInt(obj, "y");
			int z = requireInt(obj, "z");
			String block = validateBlockSpec(requireNonBlankString(obj, "block"), "block");
			commands.add("setblock " + x + " " + y + " " + z + " " + block);
		}
		return commands;
	}

	static List<String> compilePaletteRegion(JsonObject arguments) {
		int[] min = readVec3(arguments, "min");
		int[] max = readVec3(arguments, "max");
		int minX = Math.min(min[0], max[0]);
		int maxX = Math.max(min[0], max[0]);
		int minY = Math.min(min[1], max[1]);
		int maxY = Math.max(min[1], max[1]);
		int minZ = Math.min(min[2], max[2]);
		int maxZ = Math.max(min[2], max[2]);

		long volume = checkedBoxVolume(minX, minY, minZ, maxX, maxY, maxZ, MAX_REGION_VOLUME);

		JsonArray paletteArr = requireArray(arguments, "palette");
		JsonArray voxelsArr = requireArray(arguments, "voxels");
		if (paletteArr.isEmpty()) {
			throw new IllegalArgumentException("'palette' must not be empty");
		}
		if (voxelsArr.size() != volume) {
			throw new IllegalArgumentException(
					"Expected " + volume + " voxels in (y,z,x) order, got " + voxelsArr.size()
			);
		}

		List<String> palette = new ArrayList<>(paletteArr.size());
		for (JsonElement elem : paletteArr) {
			if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
				throw new IllegalArgumentException("Each entry in 'palette' must be a string");
			}
			palette.add(validateBlockSpec(elem.getAsString().trim(), "palette"));
		}

		int[] voxels = new int[voxelsArr.size()];
		for (int i = 0; i < voxelsArr.size(); i++) {
			voxels[i] = readIntElement(voxelsArr.get(i), "voxels[" + i + "]");
			if (voxels[i] < 0 || voxels[i] >= palette.size()) {
				throw new IllegalArgumentException("Palette index out of range at voxels[" + i + "]: " + voxels[i]);
			}
		}

		// Run-length encode along X into /fill commands to minimize dispatched commands.
		List<String> commands = new ArrayList<>();
		int cursor = 0;
		for (int y = minY; y <= maxY; y++) {
			for (int z = minZ; z <= maxZ; z++) {
				int x = minX;
				while (x <= maxX) {
					int idx = voxels[cursor];
					String block = palette.get(idx);
					int runStart = x;
					while (x + 1 <= maxX && voxels[cursor + 1] == idx) {
						x++;
						cursor++;
					}
					if (commands.size() >= MAX_COMPILED_COMMANDS) {
						throw new IllegalArgumentException(
								"Region compiles to more than " + MAX_COMPILED_COMMANDS
										+ " commands. Split it into smaller regions or use fill_box."
						);
					}
					if (runStart == x) {
						commands.add("setblock " + x + " " + y + " " + z + " " + block);
					} else {
						commands.add("fill " + runStart + " " + y + " " + z + " " + x + " " + y + " " + z + " " + block);
					}
					x++;
					cursor++;
				}
			}
		}
		return commands;
	}

	private static UndoHistory.CaptureOutcome captureSparseBounds(JsonArray blocks) {
		int minX = Integer.MAX_VALUE;
		int minY = Integer.MAX_VALUE;
		int minZ = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE;
		int maxY = Integer.MIN_VALUE;
		int maxZ = Integer.MIN_VALUE;
		for (JsonElement elem : blocks) {
			if (!elem.isJsonObject()) {
				return UndoHistory.CaptureOutcome.skipped("Undo snapshot skipped: invalid block entry.");
			}
			JsonObject obj = elem.getAsJsonObject();
			int x = requireInt(obj, "x");
			int y = requireInt(obj, "y");
			int z = requireInt(obj, "z");
			minX = Math.min(minX, x);
			minY = Math.min(minY, y);
			minZ = Math.min(minZ, z);
			maxX = Math.max(maxX, x);
			maxY = Math.max(maxY, y);
			maxZ = Math.max(maxZ, z);
		}
		return UndoHistory.capture("write_region", minX, minY, minZ, maxX, maxY, maxZ);
	}

	private static ToolResult dispatchCommands(List<String> commands, ToolContext context) {
		return dispatchCommands(commands, context, "");
	}

	private static ToolResult dispatchCommands(List<String> commands, ToolContext context, String undoNote) {
		CommandDispatcher.DispatchResult result = CommandDispatcher.dispatchAndAwait(commands, context);
		if (result.cancelled()) {
			return ToolResult.error(
					"Cancelled after dispatching " + result.dispatched() + "/" + result.total()
							+ " commands: " + result.message()
			);
		}
		JsonObject out = new JsonObject();
		out.addProperty("dispatched", result.dispatched());
		if (undoNote != null && !undoNote.isBlank()) {
			out.addProperty("undoNote", undoNote);
		}
		out.addProperty("note", "Call get_recent_chat to inspect server command feedback/errors.");
		return ToolResult.ok(out.toString());
	}

	private static JsonArray requireArray(JsonObject args, String field) {
		if (!args.has(field) || !args.get(field).isJsonArray()) {
			throw new IllegalArgumentException("Argument '" + field + "' must be an array");
		}
		return args.getAsJsonArray(field);
	}

	private static int[] readVec3(JsonObject args, String field) {
		JsonArray arr = requireArray(args, field);
		if (arr.size() != 3) {
			throw new IllegalArgumentException("Argument '" + field + "' must be an array of 3 integers [x, y, z]");
		}
		return new int[]{
				readIntElement(arr.get(0), field + "[0]"),
				readIntElement(arr.get(1), field + "[1]"),
				readIntElement(arr.get(2), field + "[2]")
		};
	}

	private static int readIntElement(JsonElement elem, String label) {
		if (elem == null || !elem.isJsonPrimitive()) {
			throw new IllegalArgumentException("'" + label + "' must be an integer");
		}
		try {
			return elem.getAsInt();
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("'" + label + "' must be a valid integer", e);
		}
	}

	static boolean isValidTarget(String target) {
		return SAFE_TARGET.matcher(target).matches();
	}

	static String validateResourceLocation(String spec, String field) {
		if (!SAFE_RESOURCE_LOCATION.matcher(spec).matches()) {
			throw new IllegalArgumentException("Invalid identifier in '" + field + "': '" + spec + "'");
		}
		return spec;
	}

	static String validateBlockSpec(String spec, String field) {
		if (!SAFE_BLOCK_SPEC.matcher(spec).matches()) {
			throw new IllegalArgumentException("Invalid block spec in '" + field + "': '" + spec + "'");
		}
		return spec;
	}

	static String formatPlainDouble(double value) {
		return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
	}
}
