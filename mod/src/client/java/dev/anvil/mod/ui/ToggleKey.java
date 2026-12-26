package dev.anvil.mod.ui;

/** Whether a press of the key that opens Anvil should also close it. */
public final class ToggleKey {

	private ToggleKey() {}

	/**
	 * A bare letter typed into a text box is text, not a command.
	 *
	 * @param matches the press is the bound key
	 * @param modifier Ctrl or Cmd is held
	 * @param typing a text box has focus
	 * @param functionKey the press is an F key, which types nothing
	 */
	public static boolean closes(boolean matches, boolean modifier, boolean typing, boolean functionKey) {
		return matches && (modifier || !typing || functionKey);
	}
}
