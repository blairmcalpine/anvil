package dev.anvil.mod.ui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.components.MultilineTextField;
import net.minecraft.client.gui.components.Whence;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import java.util.function.Consumer;

/**
 * The prompt input: the vanilla multi-line widget, which already handles wrapping, selection, paste and
 * IME input, with Enter changed to send and Shift+Enter left to insert a new line.
 */
final class PromptBox {

	private static final int MAX_CHARS = 32_000;

	private final MultiLineEditBox widget;

	PromptBox(Font font, int x, int y, int width, int height, Component placeholder) {
		this.widget = MultiLineEditBox.builder()
				.setX(x)
				.setY(y)
				.setPlaceholder(placeholder)
				// The character counter would be drawn under the box, over the buttons.
				.setShowDecorations(false)
				.build(font, width, height, Component.literal("Prompt"));
		this.widget.setCharacterLimit(MAX_CHARS);
	}

	MultiLineEditBox widget() {
		return widget;
	}

	void onChange(Consumer<String> listener) {
		widget.setValueListener(listener);
	}

	String value() {
		return widget.getValue();
	}

	void setValue(String value) {
		widget.setValue(value);
	}

	/** Lines after wrapping, which is what the box grows with. */
	int lineCount() {
		return text().getLineCount();
	}

	void setBounds(int y, int height) {
		if (widget.getY() != y || widget.getHeight() != height) {
			widget.setY(y);
			widget.setHeight(height);
			widget.refreshScrollAmount();
		}
	}

	/** Handles Up and Down when they should recall a message. Returns whether the key was used. */
	boolean recall(KeyEvent event, InputHistory history) {
		boolean up = event.isUp();
		// With modifiers the arrows select text, which stays the widget's job.
		if ((!up && !event.isDown()) || event.modifiers() != 0) {
			return false;
		}
		MultilineTextField text = text();
		boolean onEdgeLine = text.getLineAtCursor() == (up ? 0 : text.getLineCount() - 1);
		switch (history.arrow(up, onEdgeLine, value().isEmpty(), text.cursor() == 0)) {
			case MOVE -> {
				return false;
			}
			case OLDER -> history.older(value()).ifPresent(message -> show(message, Whence.ABSOLUTE));
			case NEWER -> history.newer().ifPresent(message -> show(message, Whence.END));
			case JUMP_TO_START -> seek(Whence.ABSOLUTE);
			case JUMP_TO_END -> seek(Whence.END);
		}
		return true;
	}

	private void show(String message, Whence cursor) {
		widget.setValue(message);
		seek(cursor);
	}

	private void seek(Whence whence) {
		text().setSelecting(false);
		text().seekCursor(whence, 0);
	}

	/** Enter sends. With Shift it falls through to the widget, which inserts a new line. */
	static boolean isSend(KeyEvent event) {
		return event.isConfirmation() && !event.hasShiftDown();
	}

	private MultilineTextField text() {
		return widget.textField;
	}
}
