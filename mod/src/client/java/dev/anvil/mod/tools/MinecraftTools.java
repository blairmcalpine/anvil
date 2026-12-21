package dev.anvil.mod.tools;

import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.bridge.GameThreadBridge;

import net.minecraft.client.player.LocalPlayer;

import static dev.anvil.mod.tools.ToolSupport.objectSchema;
import static dev.anvil.mod.tools.ToolSupport.property;
import static dev.anvil.mod.tools.ToolSupport.requireFiniteDouble;
import static dev.anvil.mod.tools.ToolSupport.requireNonBlankString;
import static dev.anvil.mod.tools.ToolSupport.round2;

/**
 * Default Minecraft toolset following the "act like the player" principle:
 * <ul>
 *   <li>Perception tools ({@link PerceptionTools}) let the agent "see" the world compactly</li>
 *   <li>Player actions work in survival without cheats (look, chat)</li>
 *   <li>Commands work in creative / with cheats (run slash commands)</li>
 * </ul>
 * Additional player-action tools (walk, mine, place, attack, inventory click) plug straight into this registry.
 */
public final class MinecraftTools {

	private MinecraftTools() {}

	public static ToolRegistry createDefaultRegistry() {
		ToolRegistry registry = new ToolRegistry();
		PerceptionTools.registerAll(registry);
		return registry
				.register(lookAtTool())
				.register(sendChatTool())
				.register(runCommandTool());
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
}
