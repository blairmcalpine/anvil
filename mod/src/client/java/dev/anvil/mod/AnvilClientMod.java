package dev.anvil.mod;

import com.mojang.blaze3d.platform.InputConstants;

import dev.anvil.mod.bridge.AnvilRuntime;
import dev.anvil.mod.bridge.ChatHistory;
import dev.anvil.mod.bridge.CommandDispatcher;
import dev.anvil.mod.bridge.UndoHistory;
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

/**
 * Fabric client entrypoint for Anvil.
 *
 * <p>UI-first entrypoint: press {@code G} (rebindable in Controls) or run {@code /anvil}
 * to open {@link AnvilScreen}.
 */
public final class AnvilClientMod implements ClientModInitializer {

	private AnvilRuntime runtime;
	private KeyMapping openUiKey;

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
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
			if (this.runtime != null) {
				this.runtime.onDisconnect();
			}
		});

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
}
