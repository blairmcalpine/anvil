package dev.anvil.mod.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.OutputLimit;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.bridge.ChatHistory;
import dev.anvil.mod.bridge.CommandDispatcher;
import dev.anvil.mod.bridge.CommandRegions;
import dev.anvil.mod.bridge.UndoHistory;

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
import static dev.anvil.mod.tools.ToolSupport.requireInt;
import static dev.anvil.mod.tools.ToolSupport.requireNonBlankString;
import static dev.anvil.mod.tools.ToolSupport.stripLeadingSlash;

/**
 * Non-intrusive collaboration tools that operate alongside the player
 * without hijacking the player's camera, hotbar, or movement:
 * <ul>
 *   <li>{@code get_recent_chat} — inspect recent chat, including command feedback from remote servers</li>
 *   <li>{@code run_commands} — execute a batch of slash commands in one turn</li>
 *   <li>{@code write_region} — lossless bulk world-edit mirror of {@code read_region}</li>
 *   <li>{@code fill_box} — ergonomic {@code /fill} wrapper (replace/hollow/outline/destroy/keep)</li>
 *   <li>{@code clone_region} — copy/paste an existing box via {@code /clone}</li>
 * </ul>
 */
final class WorldEditTools {

	private static final int DEFAULT_CHAT_LIMIT = 30;
	private static final int MAX_CHAT_LIMIT = 100;
	private static final int MAX_BATCH_COMMANDS = 4_096;
	private static final int MAX_COMPILED_COMMANDS = 16_384;
	private static final int MAX_REGION_VOLUME = 32_768;
	private static final int MAX_FILL_VOLUME = 32_768;
	private static final int MAX_SPARSE_BLOCKS = 8_192;

	private static final Set<String> FILL_MODES = Set.of("replace", "hollow", "outline", "destroy", "keep");
	private static final Set<String> CLONE_MODES = Set.of("replace", "masked", "filtered");

	private static final Pattern SAFE_BLOCK_SPEC = Pattern.compile(
			"([a-z0-9_.-]+:)?[a-z0-9_./-]+(\\[[a-z0-9_.,=:-]+\\])?"
	);

	private WorldEditTools() {}

	static void registerAll(ToolRegistry registry) {
		registry
				.register(getRecentChatTool())
				.register(runCommandsTool())
				.register(writeRegionTool())
				.register(fillBoxTool())
				.register(cloneRegionTool());
	}

	private static Tool getRecentChatTool() {
		return new Tool() {
			@Override
			public String name() {
				return "get_recent_chat";
			}

			/** The newest messages are last, and they are the ones that answer "did that command work?". */
			@Override
			public OutputLimit outputLimit() {
				return new OutputLimit(0, OutputLimit.Keep.TAIL, "Use filter or a smaller limit to see older messages.");
			}

			@Override
			public String description() {
				return "Read recent in-game chat and server messages. Command and build tools already return their "
						+ "output and errors, so only use this for command feedback a remote server's result is missing.";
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
				return "Execute a batch of Minecraft slash commands sequentially (without leading slashes, max "
						+ MAX_BATCH_COMMANDS + "). "
						+ "Ideal for building structures with /fill, /setblock, and /clone in a single turn. "
						+ "Returns each command's output and errors.";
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

				CommandRegions.Result regions = CommandRegions.parse(commands);
				return dispatchCommands("run_commands", commands, regions.regions(), regions.cannotUndo(), context);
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
						+ "Accepts palette mode ({min:[x,y,z], max:[x,y,z], palette:[...], runs:[[paletteIdx,count],...]} "
						+ "matching read_region, or flat voxels:[...]) or sparse mode ({blocks:[{x,y,z,block}]}). "
						+ "Emits at most " + MAX_COMPILED_COMMANDS + " commands per call.";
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
				blocksArr.addProperty("description", "Sparse list of individual blocks to place (max " + MAX_SPARSE_BLOCKS + ").");
				blocksArr.add("items", blockEntry);

				JsonObject runPair = new JsonObject();
				runPair.addProperty("type", "array");
				runPair.add("items", intItem.deepCopy());
				runPair.addProperty("minItems", 2);
				runPair.addProperty("maxItems", 2);

				JsonObject runsArray = new JsonObject();
				runsArray.addProperty("type", "array");
				runsArray.addProperty("description", "Run-length encoded [paletteIndex, count] pairs in (y,z,x) order (matches read_region).");
				runsArray.add("items", runPair);

				props.add("min", intArray);
				props.add("max", intArray.deepCopy());
				props.add("palette", strArray);
				props.add("runs", runsArray);
				props.add("voxels", voxelsArray);
				props.add("blocks", blocksArr);
				return objectSchema(props);
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.WORLD_ACTION;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				if (arguments == null) {
					return ToolResult.error("Missing arguments for write_region.");
				}
				boolean hasSparse = arguments.has("blocks");
				boolean hasPalette = arguments.has("min") || arguments.has("max")
						|| arguments.has("palette") || arguments.has("runs") || arguments.has("voxels");
				if (hasSparse && hasPalette) {
					return ToolResult.error(
							"Provide either sparse 'blocks' OR palette fields ('min', 'max', 'palette', 'runs'/'voxels'), not both."
					);
				}

				List<String> commands;
				List<UndoHistory.Box> regions = new ArrayList<>();
				if (hasSparse) {
					JsonArray sparseBlocks = requireArray(arguments, "blocks");
					commands = compileSparseBlocks(sparseBlocks);
					for (JsonElement elem : sparseBlocks) {
						JsonObject block = elem.getAsJsonObject();
						regions.add(UndoHistory.Box.at(requireInt(block, "x"), requireInt(block, "y"), requireInt(block, "z")));
					}
				} else if (arguments.has("min") && arguments.has("max")
						&& arguments.has("palette") && arguments.has("voxels")) {
					commands = compilePaletteRegion(arguments);
					if (!commands.isEmpty()) {
						int[] min = readVec3(arguments, "min");
						int[] max = readVec3(arguments, "max");
						regions.add(UndoHistory.Box.of(min[0], min[1], min[2], max[0], max[1], max[2]));
					}
				} else {
					return ToolResult.error(
							"Provide either sparse 'blocks' array or palette fields ('min', 'max', 'palette', 'voxels')."
					);
				}

				if (commands.isEmpty()) {
					return ToolResult.ok("No blocks to place.");
				}
				return dispatchCommands("write_region", commands, regions, null, context);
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
				return PermissionKind.WORLD_ACTION;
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

				return dispatchCommands("fill_box", List.of(cmd.toString()),
						List.of(UndoHistory.Box.of(x1, y1, z1, x2, y2, z2)), null, context);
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
				return PermissionKind.WORLD_ACTION;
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
				List<UndoHistory.Box> regions = new ArrayList<>();
				String cannotUndo = null;
				if (destMaxXLong > Integer.MAX_VALUE || destMaxYLong > Integer.MAX_VALUE || destMaxZLong > Integer.MAX_VALUE) {
					cannotUndo = "destination coordinates overflow";
				} else {
					regions.add(UndoHistory.Box.of(dx, dy, dz, (int) destMaxXLong, (int) destMaxYLong, (int) destMaxZLong));
				}
				return dispatchCommands("clone_region", List.of(cmd.toString()), regions, cannotUndo, context);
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
		if (paletteArr.isEmpty()) {
			throw new IllegalArgumentException("'palette' must not be empty");
		}
		boolean hasRuns = arguments.has("runs");
		boolean hasVoxels = arguments.has("voxels");
		if (hasRuns == hasVoxels) {
			throw new IllegalArgumentException("Provide exactly one of 'runs' (RLE) or 'voxels' (flat) in palette mode");
		}

		List<String> palette = new ArrayList<>(paletteArr.size());
		for (JsonElement elem : paletteArr) {
			if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
				throw new IllegalArgumentException("Each entry in 'palette' must be a string");
			}
			palette.add(validateBlockSpec(elem.getAsString().trim(), "palette"));
		}

		int[] voxels = new int[(int) volume];
		if (hasRuns) {
			JsonArray runsArr = requireArray(arguments, "runs");
			int outPos = 0;
			for (int i = 0; i < runsArr.size(); i++) {
				JsonElement elem = runsArr.get(i);
				if (!elem.isJsonArray() || elem.getAsJsonArray().size() != 2) {
					throw new IllegalArgumentException("runs[" + i + "] must be a [paletteIndex, count] pair");
				}
				JsonArray pair = elem.getAsJsonArray();
				int idx = readIntElement(pair.get(0), "runs[" + i + "][0]");
				int count = readIntElement(pair.get(1), "runs[" + i + "][1]");
				if (idx < 0 || idx >= palette.size()) {
					throw new IllegalArgumentException("Palette index out of range at runs[" + i + "]: " + idx);
				}
				if (count <= 0) {
					throw new IllegalArgumentException("Run count must be positive at runs[" + i + "]: " + count);
				}
				if (outPos + (long) count > volume) {
					throw new IllegalArgumentException("RLE runs exceed box volume " + volume + " at runs[" + i + "]");
				}
				for (int j = 0; j < count; j++) {
					voxels[outPos++] = idx;
				}
			}
			if (outPos != volume) {
				throw new IllegalArgumentException(
						"Expected " + volume + " voxels from 'runs' in (y,z,x) order, got " + outPos
				);
			}
		} else {
			JsonArray voxelsArr = requireArray(arguments, "voxels");
			if (voxelsArr.size() != volume) {
				throw new IllegalArgumentException(
						"Expected " + volume + " voxels in (y,z,x) order, got " + voxelsArr.size()
				);
			}
			for (int i = 0; i < voxelsArr.size(); i++) {
				voxels[i] = readIntElement(voxelsArr.get(i), "voxels[" + i + "]");
				if (voxels[i] < 0 || voxels[i] >= palette.size()) {
					throw new IllegalArgumentException("Palette index out of range at voxels[" + i + "]: " + voxels[i]);
				}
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

	private static ToolResult dispatchCommands(
			String label,
			List<String> commands,
			List<UndoHistory.Box> regions,
			String cannotUndo,
			ToolContext context
	) {
		UndoHistory.Applied applied = UndoHistory.shared().apply(
				label, regions, cannotUndo, context, () -> CommandDispatcher.dispatchAndAwait(commands, context));
		CommandDispatcher.DispatchResult result = applied.result();
		JsonObject out = new JsonObject();
		out.addProperty("dispatched", result.dispatched());
		if (!applied.note().isEmpty()) {
			out.addProperty("undoNote", applied.note());
		}
		result.output().addTo(out);
		if (result.cancelled()) {
			return ToolResult.error(
					"Cancelled after dispatching " + result.dispatched() + "/" + result.total()
							+ " commands: " + result.message() + "\n" + out
			);
		}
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

	static String validateBlockSpec(String spec, String field) {
		if (!SAFE_BLOCK_SPEC.matcher(spec).matches()) {
			throw new IllegalArgumentException("Invalid block spec in '" + field + "': '" + spec + "'");
		}
		return spec;
	}
}
