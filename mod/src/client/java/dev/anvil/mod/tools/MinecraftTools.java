package dev.anvil.mod.tools;

import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.core.tool.WebFetchTool;
import dev.anvil.mod.bridge.GameThreadBridge;

import static dev.anvil.mod.tools.ToolSupport.objectSchema;
import static dev.anvil.mod.tools.ToolSupport.property;
import static dev.anvil.mod.tools.ToolSupport.rejectNewlines;
import static dev.anvil.mod.tools.ToolSupport.requireNonBlankString;
import static dev.anvil.mod.tools.ToolSupport.stripLeadingSlash;

/**
 * Default Minecraft toolset operating alongside the player (never hijacking camera,
 * hotbar, or movement):
 * <ul>
 *   <li>{@link PerceptionTools} — off-screen renders, lossless {@code read_region}, and state inspection</li>
 *   <li>{@link WorldEditTools} — {@code get_recent_chat}, batched {@code run_commands}, and bulk {@code write_region}</li>
 *   <li>Single {@code send_chat} and {@code run_command} utilities</li>
 * </ul>
 */
public final class MinecraftTools {

	private MinecraftTools() {}

	public static ToolRegistry createDefaultRegistry() {
		ToolRegistry registry = new ToolRegistry();
		PerceptionTools.registerAll(registry);
		WorldEditTools.registerAll(registry);
		BuilderTools.registerAll(registry);
		return registry
				.register(new WebFetchTool())
				.register(sendChatTool())
				.register(runCommandTool());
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
				rejectNewlines(message, "message");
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
				return "Execute a Minecraft slash command (e.g. 'time set day' or 'fill 0 64 0 5 64 5 oak_planks').";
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
				String cmd = stripLeadingSlash(raw);
				if (cmd.isEmpty()) {
					throw new IllegalArgumentException("Argument 'command' must not be empty");
				}
				rejectNewlines(cmd, "command");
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
