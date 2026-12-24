package dev.anvil.mod.ui;

import dev.anvil.mod.bridge.AnvilRuntime;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Shows a {@link Notice} as a vanilla toast with a quiet chime. Callable from any thread. */
public final class ToastNotifier implements Consumer<Notice> {

	private static final long DISPLAY_MS = 8_000;
	private static final float CHIME_VOLUME = 0.35f;

	private final AnvilRuntime runtime;
	/** One toast slot per tab, so a tab's newer notice replaces its older one. */
	private final Map<Integer, SystemToast.SystemToastId> slots = new HashMap<>();

	public ToastNotifier(AnvilRuntime runtime) {
		this.runtime = runtime;
	}

	@Override
	public void accept(Notice notice) {
		Minecraft client = Minecraft.getInstance();
		client.execute(() -> show(client, notice));
	}

	private void show(Minecraft client, Notice notice) {
		boolean screenOpen = client.gui.screen() instanceof AnvilScreen;
		if (!notice.isNews(screenOpen, runtime.activeTab().id())) {
			return;
		}
		SystemToast.addOrUpdate(
				client.gui.toastManager(),
				slots.computeIfAbsent(notice.tabId(), id -> new SystemToast.SystemToastId(DISPLAY_MS)),
				Component.literal("Anvil · " + notice.tabTitle()),
				Component.literal(notice.message()));
		client.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.NOTE_BLOCK_CHIME, 1.0f, CHIME_VOLUME));
	}
}
