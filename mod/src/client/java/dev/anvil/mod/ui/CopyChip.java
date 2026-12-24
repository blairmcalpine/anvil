package dev.anvil.mod.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/** The "Copy" button that appears in the corner of a reply or error while the mouse is over it. */
final class CopyChip {

	/** Width that replies and errors leave free on the right, so the button never covers text. */
	static final int GUTTER = 36;

	private static final long CONFIRM_MS = 1_500;
	private static final int PADDING = 3;

	private String text;
	private long entryId;
	private int left;
	private int right;
	private int top;
	private long copiedId;
	private long copiedAtMs;

	/** Forgets the button of the previous frame. */
	void reset() {
		text = null;
	}

	void draw(
			GuiGraphicsExtractor graphics,
			Font font,
			long hoveredId,
			String copyText,
			int rightEdge,
			int rowTop,
			double mouseX,
			double mouseY
	) {
		boolean copied = hoveredId == copiedId && System.currentTimeMillis() - copiedAtMs < CONFIRM_MS;
		String label = copied ? "Copied" : "Copy";
		text = copyText;
		entryId = hoveredId;
		right = rightEdge;
		left = right - font.width(label) - PADDING * 2;
		top = rowTop;
		graphics.fill(left, top - 1, right, top + 9, contains(mouseX, mouseY) ? 0xFF3A414D : 0xFF252B34);
		graphics.text(font, label, left + PADDING, top, 0xFF9AA5B4, false);
	}

	/** Copies and returns true if the click landed on the button. */
	boolean click(double x, double y) {
		if (text == null || !contains(x, y)) {
			return false;
		}
		Minecraft.getInstance().keyboardHandler.setClipboard(text);
		copiedId = entryId;
		copiedAtMs = System.currentTimeMillis();
		return true;
	}

	private boolean contains(double x, double y) {
		return x >= left && x < right && y >= top - 1 && y < top + 9;
	}
}
