package dev.anvil.mod;

import com.mojang.brigadier.arguments.StringArgumentType;

import dev.anvil.mod.bridge.AnvilRuntime;
import dev.anvil.mod.bridge.ChatHistory;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Fabric client entrypoint for Anvil.
 *
 * <p>In-game commands:
 * <ul>
 *   <li>{@code /anvil ask <prompt>} — send a task/question to the LLM agent</li>
 *   <li>{@code /anvil stop} — cancel the currently running agent turn</li>
 *   <li>{@code /anvil clear} — clear conversation history</li>
 *   <li>{@code /anvil reload} — reload {@code config/anvil/anvil.json} and rebuild provider</li>
 * </ul>
 */
public final class AnvilClientMod implements ClientModInitializer {

	private AnvilRuntime runtime;

	@Override
	public void onInitializeClient() {
		ChatHistory.register();
		this.runtime = new AnvilRuntime(FabricLoader.getInstance().getConfigDir().resolve("anvil"));

		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
			if (this.runtime != null) {
				this.runtime.close();
			}
		});

		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
				dispatcher.register(ClientCommands.literal("anvil")
						.then(ClientCommands.literal("ask")
								.then(ClientCommands.argument("prompt", StringArgumentType.greedyString())
										.executes(ctx -> {
											String prompt = StringArgumentType.getString(ctx, "prompt");
											runtime.ask(prompt);
											return 1;
										})))
						.then(ClientCommands.literal("resume")
								.executes(ctx -> {
									runtime.resume();
									return 1;
								}))
						.then(ClientCommands.literal("steer")
								.then(ClientCommands.argument("message", StringArgumentType.greedyString())
										.executes(ctx -> {
											String message = StringArgumentType.getString(ctx, "message");
											runtime.steer(message);
											return 1;
										})))
						.then(ClientCommands.literal("stop")
								.executes(ctx -> {
									runtime.stop();
									return 1;
								}))
						.then(ClientCommands.literal("clear")
								.executes(ctx -> {
									runtime.clearHistory();
									return 1;
								}))
						.then(ClientCommands.literal("reload")
								.executes(ctx -> {
									runtime.reload();
									return 1;
								}))
				)
		);
	}
}
