package dev.anvil.mod.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.bridge.CommandDispatcher;
import dev.anvil.mod.bridge.UndoHistory;
import dev.anvil.mod.builder.BuildPalettes;
import dev.anvil.mod.builder.Facing;
import dev.anvil.mod.builder.StructureCompiler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.anvil.mod.tools.ToolSupport.objectSchema;
import static dev.anvil.mod.tools.ToolSupport.optionalInt;
import static dev.anvil.mod.tools.ToolSupport.optionalString;
import static dev.anvil.mod.tools.ToolSupport.property;
import static dev.anvil.mod.tools.ToolSupport.requireInt;
import static dev.anvil.mod.tools.ToolSupport.requireNonBlankString;

/**
 * High-level parametric building tools backed by {@link StructureCompiler}.
 * Deterministic Java code handles stair orientation, paired doors, overhang math, and rotation.
 */
final class BuilderTools {

	private BuilderTools() {}

	static void registerAll(ToolRegistry registry) {
		registry
				.register(getBuildPalettesTool())
				.register(buildBoxRoomTool())
				.register(buildGableRoofTool())
				.register(buildBlueprintTool());
	}

	private static Tool getBuildPalettesTool() {
		return new Tool() {
			@Override
			public String name() {
				return "get_build_palettes";
			}

			@Override
			public String description() {
				return "List curated architectural Minecraft block palettes (foundation, walls, accent, pillars, "
						+ "roof stairs/ridge, trim, window, door, lighting, and design notes). "
						+ "Optional 'style' filter (e.g. 'spruce_cottage', 'stone_watchtower', 'modern_quartz').";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("style", property("string", "Optional style name filter."));
				return objectSchema(props);
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				String style = optionalString(arguments, "style", "");
				List<BuildPalettes.Palette> list = style.isEmpty()
						? BuildPalettes.all()
						: BuildPalettes.find(style).map(List::of).orElse(List.of());
				if (list.isEmpty()) {
					return ToolResult.error("Unknown style '" + style + "'. Call with no style to list all palettes.");
				}
				JsonArray arr = new JsonArray();
				for (BuildPalettes.Palette p : list) {
					JsonObject obj = new JsonObject();
					obj.addProperty("style", p.style());
					obj.addProperty("foundation", p.foundation());
					obj.addProperty("wallPrimary", p.wallPrimary());
					obj.addProperty("wallAccent", p.wallAccent());
					obj.addProperty("pillar", p.pillar());
					obj.addProperty("roofStair", p.roofStair());
					obj.addProperty("roofRidge", p.roofRidge());
					obj.addProperty("trim", p.trim());
					obj.addProperty("window", p.window());
					obj.addProperty("door", p.door());
					obj.addProperty("lighting", p.lighting());
					obj.addProperty("notes", p.notes());
					arr.add(obj);
				}
				return ToolResult.ok(arr.toString());
			}
		};
	}

	private static Tool buildBoxRoomTool() {
		return new Tool() {
			@Override
			public String name() {
				return "build_box_room";
			}

			@Override
			public String description() {
				return "Build a complete rectangular room with flush floor, hollow walls, optional corner pillars, "
						+ "centered windows, and a paired door (lower+upper emitted atomically).";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("minX", property("integer", "Minimum X corner."));
				props.add("floorY", property("integer", "Y level of the floor."));
				props.add("minZ", property("integer", "Minimum Z corner."));
				props.add("widthX", property("integer", "Width along X (3 to 48)."));
				props.add("depthZ", property("integer", "Depth along Z (3 to 48)."));
				props.add("wallHeight", property("integer", "Wall height above floor (2 to 24)."));
				props.add("floorBlock", property("string", "Floor block ID, e.g. 'spruce_planks'."));
				props.add("wallBlock", property("string", "Wall block ID, e.g. 'oak_planks'."));
				props.add("pillarBlock", property("string", "Optional corner pillar block ID, e.g. 'oak_log'."));
				props.add("doorBlock", property("string", "Optional door block ID, e.g. 'oak_door'."));
				props.add("doorSide", property("string", "Optional wall for the door: north, south, east, or west."));
				props.add("windowBlock", property("string", "Optional window block ID, e.g. 'glass_pane'."));
				return objectSchema(props, "minX", "floorY", "minZ", "widthX", "depthZ", "wallHeight", "floorBlock", "wallBlock");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.COMMAND;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int minX = requireInt(arguments, "minX");
				int floorY = requireInt(arguments, "floorY");
				int minZ = requireInt(arguments, "minZ");
				int widthX = requireInt(arguments, "widthX");
				int depthZ = requireInt(arguments, "depthZ");
				int wallHeight = requireInt(arguments, "wallHeight");
				String floorBlock = WorldEditTools.validateBlockSpec(requireNonBlankString(arguments, "floorBlock"), "floorBlock");
				String wallBlock = WorldEditTools.validateBlockSpec(requireNonBlankString(arguments, "wallBlock"), "wallBlock");
				String pillar = optionalValidatedBlock(arguments, "pillarBlock");
				String door = optionalValidatedBlock(arguments, "doorBlock");
				String window = optionalValidatedBlock(arguments, "windowBlock");
				String doorSideRaw = optionalString(arguments, "doorSide", "");
				Facing doorSide = doorSideRaw.isEmpty() ? Facing.SOUTH : Facing.parse(doorSideRaw);

				StructureCompiler.CompiledBuild build = StructureCompiler.compileBoxRoom(
						minX, floorY, minZ, widthX, depthZ, wallHeight,
						floorBlock, wallBlock, pillar, door, doorSide, window
				);
				return executeBuild("build_box_room", build, context);
			}
		};
	}

	private static Tool buildGableRoofTool() {
		return new Tool() {
			@Override
			public String name() {
				return "build_gable_roof";
			}

			@Override
			public String description() {
				return "Build a properly oriented gable roof over a rectangular wall top. "
						+ "Automatically computes stair facing, even/odd apex ridge, overhang, and gable triangles.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("minX", property("integer", "Wall footprint minimum X."));
				props.add("baseY", property("integer", "Y level where the lowest roof row sits."));
				props.add("minZ", property("integer", "Wall footprint minimum Z."));
				props.add("widthX", property("integer", "Wall footprint width along X (2 to 48)."));
				props.add("depthZ", property("integer", "Wall footprint depth along Z (2 to 48)."));
				props.add("overhang", property("integer", "Eave overhang in blocks (0 to 3, default 1)."));
				props.add("stairBlock", property("string", "Stair block ID, e.g. 'spruce_stairs'."));
				props.add("gableFillBlock", property("string", "Optional block ID for triangular gable ends."));
				props.add("ridgeBlock", property("string", "Optional apex cap block/slab for odd-span roofs."));
				props.add("axis", property("string", "Optional ridge axis: 'x' or 'z' (defaults to longer side)."));
				return objectSchema(props, "minX", "baseY", "minZ", "widthX", "depthZ", "stairBlock");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.COMMAND;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int minX = requireInt(arguments, "minX");
				int baseY = requireInt(arguments, "baseY");
				int minZ = requireInt(arguments, "minZ");
				int widthX = requireInt(arguments, "widthX");
				int depthZ = requireInt(arguments, "depthZ");
				int overhang = optionalInt(arguments, "overhang", 1, 0, 3);
				String stair = WorldEditTools.validateBlockSpec(requireNonBlankString(arguments, "stairBlock"), "stairBlock");
				String gable = optionalValidatedBlock(arguments, "gableFillBlock");
				String ridge = optionalValidatedBlock(arguments, "ridgeBlock");
				String axis = optionalString(arguments, "axis", "");

				StructureCompiler.CompiledBuild build = StructureCompiler.compileGableRoof(
						minX, baseY, minZ, widthX, depthZ, overhang, stair, gable, ridge, axis
				);
				return executeBuild("build_gable_roof", build, context);
			}
		};
	}

	private static Tool buildBlueprintTool() {
		return new Tool() {
			@Override
			public String name() {
				return "build_blueprint";
			}

			@Override
			public String description() {
				return "Build a custom structure from ASCII layers (bottom to top; row 0 = north, col 0 = west) "
						+ "and a character-to-block legend. Supports rotation via 'facing' and auto-pairs doors.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("originX", property("integer", "Minimum X placement coordinate."));
				props.add("originY", property("integer", "Bottom layer Y coordinate."));
				props.add("originZ", property("integer", "Minimum Z placement coordinate."));
				props.add("facing", property("string", "Optional rotation target facing: south (default), north, east, west."));

				JsonObject row = new JsonObject();
				row.addProperty("type", "string");
				JsonObject layer = new JsonObject();
				layer.addProperty("type", "array");
				layer.add("items", row);
				JsonObject layers = new JsonObject();
				layers.addProperty("type", "array");
				layers.addProperty("description", "Layers bottom-to-top; each layer is an array of equal-length row strings.");
				layers.add("items", layer);
				props.add("layers", layers);

				JsonObject legend = new JsonObject();
				legend.addProperty("type", "object");
				legend.addProperty("description", "Map single characters to block IDs/states (space = skip).");
				props.add("legend", legend);

				return objectSchema(props, "originX", "originY", "originZ", "layers", "legend");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.COMMAND;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int ox = requireInt(arguments, "originX");
				int oy = requireInt(arguments, "originY");
				int oz = requireInt(arguments, "originZ");
				String facingRaw = optionalString(arguments, "facing", "south");
				Facing facing = Facing.parse(facingRaw);

				if (!arguments.has("layers") || !arguments.get("layers").isJsonArray()) {
					throw new IllegalArgumentException("Missing required array argument: 'layers'");
				}
				if (!arguments.has("legend") || !arguments.get("legend").isJsonObject()) {
					throw new IllegalArgumentException("Missing required object argument: 'legend'");
				}

				List<List<String>> layers = new ArrayList<>();
				for (JsonElement layerElem : arguments.getAsJsonArray("layers")) {
					if (!layerElem.isJsonArray()) {
						throw new IllegalArgumentException("Each layer must be an array of strings");
					}
					List<String> rows = new ArrayList<>();
					for (JsonElement rowElem : layerElem.getAsJsonArray()) {
						if (!rowElem.isJsonPrimitive() || !rowElem.getAsJsonPrimitive().isString()) {
							throw new IllegalArgumentException("Each layer row must be a string");
						}
						rows.add(rowElem.getAsString());
					}
					layers.add(rows);
				}

				Map<Character, String> legend = new LinkedHashMap<>();
				for (Map.Entry<String, JsonElement> entry : arguments.getAsJsonObject("legend").entrySet()) {
					if (entry.getKey().length() != 1) {
						throw new IllegalArgumentException("Legend keys must be single characters, got '" + entry.getKey() + "'");
					}
					if (!entry.getValue().isJsonPrimitive() || !entry.getValue().getAsJsonPrimitive().isString()) {
						throw new IllegalArgumentException("Legend value for '" + entry.getKey() + "' must be a string");
					}
					String spec = WorldEditTools.validateBlockSpec(entry.getValue().getAsString().trim(), "legend");
					legend.put(entry.getKey().charAt(0), spec);
				}

				StructureCompiler.CompiledBuild build = StructureCompiler.compileBlueprint(ox, oy, oz, layers, legend, facing);
				return executeBuild("build_blueprint", build, context);
			}
		};
	}

	private static String optionalValidatedBlock(JsonObject args, String field) {
		String raw = optionalString(args, field, "");
		return raw.isEmpty() ? "" : WorldEditTools.validateBlockSpec(raw, field);
	}

	private static ToolResult executeBuild(String label, StructureCompiler.CompiledBuild build, ToolContext context) {
		UndoHistory.CaptureOutcome cap = UndoHistory.capture(
				label,
				build.minX(),
				build.minY(),
				build.minZ(),
				build.maxX(),
				build.maxY(),
				build.maxZ()
		);
		CommandDispatcher.DispatchResult result = CommandDispatcher.dispatchGroupsAndAwait(
				build.commandGroups(),
				context
		);
		if (result.cancelled()) {
			return ToolResult.error(
					"Cancelled " + label + " after " + result.dispatched() + "/" + result.total() + " commands."
			);
		}
		JsonObject out = new JsonObject();
		out.addProperty("dispatched", result.dispatched());
		out.addProperty("min", build.minX() + "," + build.minY() + "," + build.minZ());
		out.addProperty("max", build.maxX() + "," + build.maxY() + "," + build.maxZ());
		if (cap.warning() != null && !cap.warning().isBlank()) {
			out.addProperty("undoNote", cap.warning());
		}
		return ToolResult.ok(out.toString());
	}
}
