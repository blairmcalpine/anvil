package dev.anvil.mod.ui;

import net.minecraft.client.gui.Font;

/** Small text helpers shared by the parts of {@link AnvilScreen}. */
final class ScreenText {

	private ScreenText() {}

	static String clip(Font font, String text, int maxWidth) {
		if (font.width(text) <= maxWidth) {
			return text;
		}
		return font.plainSubstrByWidth(text, Math.max(0, maxWidth - font.width("..."))) + "...";
	}
}
