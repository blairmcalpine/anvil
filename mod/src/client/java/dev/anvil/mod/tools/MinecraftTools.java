package dev.anvil.mod.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.bridge.GameThreadBridge;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Starter Minecraft toolset following the "act like the player" principle:
 * <ul>
 *   <li>Works in survival without cheats (read state, scan, look, chat)</li>
 *   <li>Works in creative / with cheats (run slash commands)</li>
 * </ul>
 * Additional player-action tools (walk, mine, place, attack, inventory click) plug straight into this registry.
 */
public final class MinecraftTools {

	private static final int MIN_SCAN_RADIUS = 1;
	private static final int MAX_SCAN_RADIUS = 6;
	private static final int DEFAULT_SCAN_RADIUS = 3;

	private MinecraftTools() {}

	public static ToolRegistry createDefaultRegistry() {
		return new ToolRegistry()
				.register(getPlayerStateTool())
				.register(scanNearbyBlocksTool())
				.register(lookAtTool())
				.register(sendChatTool())
				.register(runCommandTool());
	}

	private static Tool getPlayerStateTool() {
		return new Tool() {
			@Override
			public String name() {
				return "get_player_state";
			}

			@Override
			public String description() {
				return "Get the player's current position, yaw/pitch, health, food level, dimension, and game mode.";
			}

			@Override
			public JsonObject parametersSchema() {
				return objectSchema(new JsonObject());
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				return GameThreadBridge.call(client -> {
					LocalPlayer p = client.player;
					if (p == null || client.level == null) {
						return ToolResult.error("Player is not currently in a world.");
					}
					String mode = client.gameMode != null ? client.gameMode.getPlayerMode().getName() : "unknown";
					JsonObject out = new JsonObject();
					out.addProperty("x", round2(p.getX()));
					out.addProperty("y", round2(p.getY()));
					out.addProperty("z", round2(p.getZ()));
					out.addProperty("yaw", round2(p.getYRot()));
					out.addProperty("pitch", round2(p.getXRot()));
					out.addProperty("health", p.getHealth());
					out.addProperty("maxHealth", p.getMaxHealth());
					out.addProperty("food", p.getFoodData().getFoodLevel());
					out.addProperty("gameMode", mode);
					out.addProperty("dimension", client.level.dimension().identifier().toString());
					return ToolResult.ok(out.toString());
				});
			}
		};
	}

	private static Tool scanNearbyBlocksTool() {
		return new Tool() {
			@Override
			public String name() {
				return "scan_nearby_blocks";
			}

			@Override
			public String description() {
				return "Scan non-air blocks around the player within a small radius (max 6).";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("radius", property("integer", "Search radius in blocks (1 to 6, default 3)."));
				return objectSchema(props);
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int radius = optionalInt(
						arguments,
						"radius",
						DEFAULT_SCAN_RADIUS,
						MIN_SCAN_RADIUS,
						MAX_SCAN_RADIUS
				);

				return GameThreadBridge.call(client -> {
					LocalPlayer p = client.player;
					Level level = client.level;
					if (p == null || level == null) {
						return ToolResult.error("Player is not currently in a world.");
					}
					BlockPos origin = p.blockPosition();
					JsonArray found = new JsonArray();
					for (int dx = -radius; dx <= radius; dx++) {
						if (context.isCancelled()) {
							return ToolResult.error("Scan cancelled.");
						}
						for (int dy = -radius; dy <= radius; dy++) {
							for (int dz = -radius; dz <= radius; dz++) {
								BlockPos pos = origin.offset(dx, dy, dz);
								BlockState state = level.getBlockState(pos);
								if (state.isAir()) {
									continue;
								}
								JsonObject entry = new JsonObject();
								entry.addProperty("x", pos.getX());
								entry.addProperty("y", pos.getY());
								entry.addProperty("z", pos.getZ());
								entry.addProperty("block", state.getBlock().getDescriptionId());
								found.add(entry);
							}
						}
					}
					return ToolResult.ok(found.toString());
				});
			}
		};
	}

	private static Tool lookAtTool() {
		return new Tool() {
			@Override
			public String name() {
				return "look_at";
			}

			@Override
			public String description() {
				return "Turn the player's camera toward a world coordinate (x, y, z).";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("x", property("number", "Target X coordinate."));
				props.add("y", property("number", "Target Y coordinate."));
				props.add("z", property("number", "Target Z coordinate."));
				return objectSchema(props, "x", "y", "z");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.WORLD_ACTION;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				double tx = requireFiniteDouble(arguments, "x");
				double ty = requireFiniteDouble(arguments, "y");
				double tz = requireFiniteDouble(arguments, "z");

				return GameThreadBridge.call(client -> {
					LocalPlayer p = client.player;
					if (p == null) {
						return ToolResult.error("Player is not currently in a world.");
					}
					double dx = tx - p.getX();
					double dy = ty - p.getEyeY();
					double dz = tz - p.getZ();
					double horiz = Math.sqrt(dx * dx + dz * dz);
					float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
					float pitch = (float) -Math.toDegrees(Math.atan2(dy, horiz));
					p.setYRot(yaw);
					p.setXRot(pitch);
					return ToolResult.ok("Looking at (" + round2(tx) + ", " + round2(ty) + ", " + round2(tz) + ").");
				});
			}
		};
	}

	private static Tool sendChatTool() {
		return new Tool() {
			@Override
			public String name() {
				return "send_chat";
			}

			@Override
			public String description() {
				return "Send a public chat message as the player.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("message", property("string", "The chat message to send (without a leading slash)."));
				return objectSchema(props, "message");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.CHAT;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				String message = requireNonBlankString(arguments, "message");
				return GameThreadBridge.call(client -> {
					if (client.player == null || client.player.connection == null) {
						return ToolResult.error("Not connected to a world.");
					}
					client.player.connection.sendChat(message);
					return ToolResult.ok("Sent chat: " + message);
				});
			}
		};
	}

	private static Tool runCommandTool() {
		return new Tool() {
			@Override
			public String name() {
				return "run_command";
			}

			@Override
			public String description() {
				return "Execute a Minecraft slash command as the player (e.g. 'time set day' or 'give @s oak_planks 16').";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("command", property("string", "Command without the leading slash."));
				return objectSchema(props, "command");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.COMMAND;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				String raw = requireNonBlankString(arguments, "command");
				String cmd = raw.startsWith("/") ? raw.substring(1).trim() : raw;
				if (cmd.isEmpty()) {
					throw new IllegalArgumentException("Argument 'command' must not be empty");
				}
				return GameThreadBridge.call(client -> {
					if (client.player == null || client.player.connection == null) {
						return ToolResult.error("Not connected to a world.");
					}
					client.player.connection.sendCommand(cmd);
					return ToolResult.ok("Dispatched command: /" + cmd);
				});
			}
		};
	}

	private static JsonObject property(String type, String description) {
		JsonObject prop = new JsonObject();
		prop.addProperty("type", type);
		prop.addProperty("description", description);
		return prop;
	}

	private static JsonObject objectSchema(JsonObject properties, String... requiredFields) {
		JsonObject schema = new JsonObject();
		schema.addProperty("type", "object");
		schema.add("properties", properties);
		if (requiredFields.length > 0) {
			JsonArray required = new JsonArray();
			for (String field : requiredFields) {
				required.add(field);
			}
			schema.add("required", required);
		}
		return schema;
	}

	private static String requireNonBlankString(JsonObject args, String field) {
		if (args == null || !args.has(field) || args.get(field).isJsonNull()) {
			throw new IllegalArgumentException("Missing required string argument: '" + field + "'");
		}
		JsonElement elem = args.get(field);
		if (!elem.isJsonPrimitive()) {
			throw new IllegalArgumentException("Argument '" + field + "' must be a string");
		}
		String value = elem.getAsString().trim();
		if (value.isEmpty()) {
			throw new IllegalArgumentException("Argument '" + field + "' must not be blank");
		}
		return value;
	}

	private static double requireFiniteDouble(JsonObject args, String field) {
		if (args == null || !args.has(field) || args.get(field).isJsonNull()) {
			throw new IllegalArgumentException("Missing required numeric argument: '" + field + "'");
		}
		JsonElement elem = args.get(field);
		if (!elem.isJsonPrimitive()) {
			throw new IllegalArgumentException("Argument '" + field + "' must be a number");
		}
		try {
			double value = elem.getAsDouble();
			if (!Double.isFinite(value)) {
				throw new IllegalArgumentException("Argument '" + field + "' must be finite");
			}
			return value;
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Argument '" + field + "' must be a valid number", e);
		}
	}

	private static int optionalInt(JsonObject args, String field, int defaultValue, int min, int max) {
		if (args == null || !args.has(field) || args.get(field).isJsonNull()) {
			return defaultValue;
		}
		JsonElement elem = args.get(field);
		if (!elem.isJsonPrimitive()) {
			throw new IllegalArgumentException("Argument '" + field + "' must be an integer");
		}
		try {
			int value = elem.getAsInt();
			return Math.max(min, Math.min(max, value));
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Argument '" + field + "' must be a valid integer", e);
		}
	}

	private static double round2(double v) {
		return Math.round(v * 100.0) / 100.0;
	}
}
