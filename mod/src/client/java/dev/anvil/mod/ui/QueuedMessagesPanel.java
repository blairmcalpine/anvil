package dev.anvil.mod.ui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** The queued follow-ups above the prompt box, each with edit and remove targets. */
final class QueuedMessagesPanel {

	enum Action {
		EDIT,
		REMOVE
	}

	record Hit(long id, Action action) {}

	private static final String EDIT = "edit";
	private static final String REMOVE = "×";
	private static final int TARGET_PADDING = 4;
	private static final int COLOR_TEXT = 0xFF9AA5B4;
	private static final int COLOR_LINK = 0xFF60A5FA;
	private static final int COLOR_REMOVE = 0xFFF87171;

	private record Target(Hit hit, int left, int right, int top) {
		boolean contains(double x, double y) {
			return x >= left && x < right && y >= top && y < top + TranscriptLayout.LINE_HEIGHT;
		}
	}

	private final List<Target> targets = new ArrayList<>();

	/** Draws up to {@code rows} rows. When they cannot all fit, the last row counts the rest. */
	void draw(
			GuiGraphicsExtractor graphics,
			Font font,
			List<MessageQueue.Queued> queued,
			int rows,
			int left,
			int right,
			int top,
			double mouseX,
			double mouseY
	) {
		targets.clear();
		int shown = queued.size() <= rows ? queued.size() : Math.max(0, rows - 1);
		int removeLeft = right - font.width(REMOVE) - TARGET_PADDING * 2;
		int editLeft = removeLeft - font.width(EDIT) - TARGET_PADDING * 2;
		int y = top + 1;
		for (MessageQueue.Queued message : queued.subList(0, shown)) {
			String flat = "Queued: " + message.text().replaceAll("\\s+", " ");
			graphics.text(font, ScreenText.clip(font, flat, editLeft - left - TARGET_PADDING), left, y, COLOR_TEXT, false);
			target(graphics, font, new Target(new Hit(message.id(), Action.EDIT), editLeft, removeLeft, y), EDIT,
					COLOR_LINK, mouseX, mouseY);
			target(graphics, font, new Target(new Hit(message.id(), Action.REMOVE), removeLeft, right, y), REMOVE,
					COLOR_REMOVE, mouseX, mouseY);
			y += TranscriptLayout.LINE_HEIGHT;
		}
		if (shown < queued.size()) {
			String more = "+" + (queued.size() - shown) + " more queued";
			graphics.text(font, more, left, y, COLOR_TEXT, false);
		}
	}

	private void target(
			GuiGraphicsExtractor graphics,
			Font font,
			Target target,
			String label,
			int color,
			double mouseX,
			double mouseY
	) {
		targets.add(target);
		if (target.contains(mouseX, mouseY)) {
			graphics.fill(target.left(), target.top() - 1, target.right(), target.top() + 9, 0x33FFFFFF);
		}
		graphics.text(font, label, target.left() + TARGET_PADDING, target.top(), color, false);
	}

	Optional<Hit> hit(double x, double y) {
		return targets.stream().filter(target -> target.contains(x, y)).map(Target::hit).findFirst();
	}

	void clear() {
		targets.clear();
	}
}
