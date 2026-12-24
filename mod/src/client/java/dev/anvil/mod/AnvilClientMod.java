package dev.anvil.mod;

import com.mojang.blaze3d.platform.InputConstants;

import dev.anvil.mod.bridge.AnvilRuntime;
import dev.anvil.mod.bridge.ChatHistory;
import dev.anvil.mod.bridge.CommandDispatcher;
import dev.anvil.mod.bridge.UndoHistory;
import dev.anvil.mod.bridge.WorldId;
import dev.anvil.mod.render.RegionGpuRenderer;
import dev.anvil.mod.ui.AnvilScreen;
import dev.anvil.mod.ui.ToastNotifier;
import dev.anvil.mod.ui.TranscriptImageCache;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Path;

/**
 * Fabric client entrypoint for Anvil.
 *
 * <p>UI-first entrypoint: press {@code G} (rebindable in Controls) or run {@code /anvil}
 * to open {@link AnvilScreen}.
 */
public final class AnvilClientMod implements ClientModInitializer {

	private AnvilRuntime runtime;
	private KeyMapping openUiKey;
	/** The connection whose world is on screen. Guarded by this. */
	private ClientPacketListener joined;

	@Override
	public void onInitializeClient() {
		ChatHistory.register();
		CommandDispatcher.register();
		UndoHistory.register();
		this.runtime = new AnvilRuntime(FabricLoader.getInstance().getConfigDir().resolve("anvil"));
		this.runtime.setNotifier(new ToastNotifier(runtime));

		this.openUiKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.anvil.open_ui",
				InputConstants.KEY_G,
				KeyMapping.Category.MISC
		));

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			while (openUiKey.consumeClick()) {
				if (client.gui.screen() == null) {
					client.gui.setScreen(new AnvilScreen(runtime));
				}
			}
		});

		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
			TranscriptImageCache.clear();
			RegionGpuRenderer.close();
			if (this.runtime != null) {
				this.runtime.close();
			}
		});
		ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> client.execute(() -> join(handler, client)));
		// Not queued: Minecraft throws away queued tasks when it disconnects, and the run would carry on.
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> leave(handler));

		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
				dispatcher.register(ClientCommands.literal("anvil")
						.executes(ctx -> {
							Minecraft client = ctx.getSource().getClient();
							client.execute(() -> client.gui.setScreen(new AnvilScreen(runtime)));
							return 1;
						})
				)
		);
	}

	private synchronized void join(ClientPacketListener handler, Minecraft client) {
		// It may already have been left by the time this queued task runs.
		if (handler.getConnection().isConnected()) {
			joined = handler;
			runtime.onJoin(worldId(handler, client));
		}
	}

	/** Runs on the network thread, and can arrive after the next world was joined. */
	private synchronized void leave(ClientPacketListener handler) {
		if (joined == handler) {
			joined = null;
			runtime.onDisconnect();
		}
	}

	private static WorldId worldId(ClientPacketListener handler, Minecraft client) {
		IntegratedServer local = client.getSingleplayerServer();
		if (local != null) {
			Path save = local.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
			return WorldId.singleplayer(save.getFileName().toString());
		}
		ServerData server = handler.getServerData();
		return WorldId.multiplayer(server != null
				? server.ip
				: String.valueOf(handler.getConnection().getRemoteAddress()));
	}
}
