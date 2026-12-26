package dev.anvil.mod.tools;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.bridge.CommandDispatcher;
import dev.anvil.mod.bridge.UndoHistory;
import dev.anvil.mod.builder.Facing;
import dev.anvil.mod.builder.StructureCompiler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.anvil.mod.tools.ToolSupport.objectSchema;
import static dev.anvil.mod.tools.ToolSupport.optionalString;
import static dev.anvil.mod.tools.ToolSupport.property;
import static dev.anvil.mod.tools.ToolSupport.requireInt;

/**
 * High-level parametric building tools backed by {@link StructureCompiler}.
 * Deterministic Java code handles stair orientation, paired doors, and rotation.
 */
final class BuilderTools {

	private BuilderTools() {}

	static void registerAll(ToolRegistry registry) {
		registry.register(buildBlueprintTool());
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
				return PermissionKind.WORLD_ACTION;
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

	private static ToolResult executeBuild(String label, StructureCompiler.CompiledBuild build, ToolContext context) {
		UndoHistory.Applied applied = UndoHistory.shared().apply(
				label,
				List.of(UndoHistory.Box.of(
						build.minX(), build.minY(), build.minZ(), build.maxX(), build.maxY(), build.maxZ())),
				null,
				context,
				() -> CommandDispatcher.dispatchGroupsAndAwait(build.commandGroups(), context)
		);
		CommandDispatcher.DispatchResult result = applied.result();
		JsonObject out = new JsonObject();
		out.addProperty("dispatched", result.dispatched());
		out.addProperty("min", build.minX() + "," + build.minY() + "," + build.minZ());
		out.addProperty("max", build.maxX() + "," + build.maxY() + "," + build.maxZ());
		if (!applied.note().isEmpty()) {
			out.addProperty("undoNote", applied.note());
		}
		result.output().addTo(out);
		if (result.cancelled()) {
			return ToolResult.error(
					"Cancelled " + label + " after " + result.dispatched() + "/" + result.total() + " commands: "
							+ result.message() + "\n" + out
			);
		}
		return ToolResult.ok(out.toString());
	}
}
