package dev.anvil.mod.ui;

import dev.anvil.mod.bridge.AnvilRuntime;
import dev.anvil.mod.bridge.SessionWorkspace;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** This world's past conversations, newest first, with actions to open and delete them. */
public final class AnvilSessionsScreen extends Screen {

	private static final int TOP = 24;
	private static final int ROW_HEIGHT = 26;
	private static final int BOTTOM = 34;
	private static final int COLOR_BG = 0xCC121417;
	private static final int COLOR_ROW = 0xE61C2026;
	private static final int COLOR_TEXT = 0xFFFFFFFF;
	private static final int COLOR_MUTED = 0xFF9AA5B4;
	private static final int COLOR_ERROR = 0xFFF87171;

	private final AnvilRuntime runtime;
	private final Screen parent;
	/** Null until read from disk. */
	private SessionWorkspace.Listing listing;
	private String failure = "";
	private int first;
	/** Session whose Delete button is waiting for a second click. */
	private String confirming = "";

	public AnvilSessionsScreen(AnvilRuntime runtime, Screen parent) {
		super(Minecraft.getInstance(), Minecraft.getInstance().font, Component.literal("Anvil Sessions"));
		this.runtime = runtime;
		this.parent = parent;
		reload();
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	public void onClose() {
		Minecraft.getInstance().gui.setScreen(parent);
	}

	private void reload() {
		runtime.listSessions().whenComplete((loaded, error) -> Minecraft.getInstance().execute(() -> {
			if (error != null) {
				failure = "Could not read saved sessions.";
			} else {
				listing = loaded;
			}
			// Not yet initialised when the list arrives first; init() runs then anyway.
			if (Minecraft.getInstance().gui.screen() == this) {
				rebuildWidgets();
			}
		}));
	}

	private int left() {
		return (this.width - rowWidth()) / 2;
	}

	private int rowWidth() {
		return Math.min(420, this.width - 20);
	}

	private int visibleRows() {
		return Math.max(1, (this.height - TOP - BOTTOM) / ROW_HEIGHT);
	}

	private List<SessionWorkspace.SavedEntry> visible() {
		if (listing == null) {
			return List.of();
		}
		List<SessionWorkspace.SavedEntry> all = listing.sessions();
		first = Math.max(0, Math.min(first, all.size() - visibleRows()));
		return all.subList(first, Math.min(all.size(), first + visibleRows()));
	}

	@Override
	protected void init() {
		int right = left() + rowWidth();
		int y = TOP;
		for (SessionWorkspace.SavedEntry entry : visible()) {
			addRenderableWidget(Button.builder(Component.literal("Open"), b -> {
				runtime.openSession(entry.id(), entry.older());
				onClose();
			}).bounds(right - 108, y + 3, 44, 18).build());
			boolean confirm = entry.id().equals(confirming);
			addRenderableWidget(Button.builder(Component.literal(confirm ? "Confirm?" : "Delete"), b -> delete(entry))
					.bounds(right - 60, y + 3, 56, 18).build());
			y += ROW_HEIGHT;
		}
		addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose())
				.bounds(this.width / 2 - 32, this.height - 26, 64, 20).build());
	}

	private void delete(SessionWorkspace.SavedEntry entry) {
		if (!entry.id().equals(confirming)) {
			confirming = entry.id();
			rebuildWidgets();
			return;
		}
		confirming = "";
		runtime.deleteSession(entry.id(), entry.older());
		// Runs after the delete, since both go through the same file thread.
		reload();
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		first -= (int) Math.signum(scrollY);
		confirming = "";
		rebuildWidgets();
		return true;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		graphics.fill(0, 0, this.width, this.height, COLOR_BG);
		graphics.centeredText(this.font, "Sessions in this world", this.width / 2, 8, COLOR_TEXT);

		if (!failure.isEmpty()) {
			graphics.centeredText(this.font, failure, this.width / 2, TOP + 8, COLOR_ERROR);
		} else if (listing == null) {
			graphics.centeredText(this.font, "Loading...", this.width / 2, TOP + 8, COLOR_MUTED);
		} else if (listing.sessions().isEmpty()) {
			graphics.centeredText(this.font, "No saved sessions yet.", this.width / 2, TOP + 8, COLOR_MUTED);
		}

		Set<String> open = runtime.openSessionIds();
		Instant now = Instant.now();
		int left = left();
		int textWidth = rowWidth() - 118;
		int y = TOP;
		for (SessionWorkspace.SavedEntry entry : visible()) {
			graphics.fill(left, y, left + rowWidth(), y + ROW_HEIGHT - 2, COLOR_ROW);
			String title = entry.title().isEmpty() ? "Untitled" : entry.title();
			if (this.font.width(title) > textWidth) {
				title = this.font.plainSubstrByWidth(title, textWidth - this.font.width("...")) + "...";
			}
			graphics.text(this.font, title, left + 6, y + 3, COLOR_TEXT, false);
			String meta = RelativeTime.since(entry.updated(), now) + " · " + entry.messageCount() + " messages"
					+ (entry.older() ? " · older, world unknown" : "")
					+ (open.contains(entry.id()) ? " · open" : "");
			graphics.text(this.font, this.font.plainSubstrByWidth(meta, textWidth), left + 6, y + 13, COLOR_MUTED, false);
			y += ROW_HEIGHT;
		}

		if (listing != null && listing.unreadable() > 0) {
			graphics.centeredText(this.font, listing.unreadable() + " unreadable file(s) left untouched",
					this.width / 2, this.height - 38, COLOR_ERROR);
		}
		super.extractRenderState(graphics);
	}
}
