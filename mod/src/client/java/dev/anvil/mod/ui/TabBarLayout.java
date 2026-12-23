package dev.anvil.mod.ui;

import java.util.ArrayList;
import java.util.List;

/**
 * Client-independent geometry of the session tab bar in {@link AnvilScreen}.
 *
 * <p>Tabs shrink to share the bar. Once they would drop below {@link #MIN_TAB_WIDTH}, only a window of
 * them is shown between {@code <} and {@code >} buttons, and that window always contains the active tab.
 *
 * @param tabs visible tabs, left to right
 * @param previous the {@code <} button, or {@code null} when every tab fits
 * @param next the {@code >} button, or {@code null} when every tab fits
 * @param add the {@code +} button
 * @param firstVisible index of the leftmost visible tab; pass it back in to keep the window stable
 */
public record TabBarLayout(List<Slot> tabs, Box previous, Box next, Box add, int firstVisible) {

	public static final int MAX_TAB_WIDTH = 120;
	public static final int MIN_TAB_WIDTH = 56;
	public static final int ARROW_WIDTH = 12;
	public static final int ADD_WIDTH = 14;
	public static final int CLOSE_WIDTH = 11;
	public static final int GAP = 2;

	public record Box(int x, int width) {
		public boolean contains(double px) {
			return px >= x && px < x + width;
		}

		public int right() {
			return x + width;
		}
	}

	/** A visible tab. {@code close} is the {@code ×} region at its right end. */
	public record Slot(int index, Box bounds, Box close) {}

	public enum Target {
		NONE,
		SELECT,
		CLOSE,
		PREVIOUS,
		NEXT,
		ADD
	}

	/** What is under a horizontal position. {@code index} is the tab index for SELECT and CLOSE, else -1. */
	public record Hit(Target target, int index) {}

	public static TabBarLayout of(int left, int width, int count, int activeIndex, int previousFirst) {
		int tabsWidth = Math.max(0, width - ADD_WIDTH - GAP);
		int fitWidth = (tabsWidth - GAP * (count - 1)) / Math.max(1, count);
		boolean overflow = count > 1 && fitWidth < MIN_TAB_WIDTH;

		int visible = count;
		int first = 0;
		int tabWidth = Math.min(MAX_TAB_WIDTH, fitWidth);
		int x = left;
		if (overflow) {
			tabsWidth = Math.max(0, tabsWidth - 2 * (ARROW_WIDTH + GAP));
			visible = Math.max(1, Math.min(count, (tabsWidth + GAP) / (MIN_TAB_WIDTH + GAP)));
			tabWidth = Math.min(MAX_TAB_WIDTH, (tabsWidth - GAP * (visible - 1)) / visible);
			first = Math.max(activeIndex - visible + 1, Math.min(previousFirst, activeIndex));
			first = Math.max(0, Math.min(first, count - visible));
			x += ARROW_WIDTH + GAP;
		}
		tabWidth = Math.max(0, tabWidth);

		List<Slot> slots = new ArrayList<>(visible);
		for (int i = first; i < first + visible; i++) {
			int closeWidth = Math.min(CLOSE_WIDTH, tabWidth / 2);
			slots.add(new Slot(i, new Box(x, tabWidth), new Box(x + tabWidth - closeWidth, closeWidth)));
			x += tabWidth + GAP;
		}

		Box previous = null;
		Box next = null;
		if (overflow) {
			previous = new Box(left, ARROW_WIDTH);
			next = new Box(x, ARROW_WIDTH);
			x += ARROW_WIDTH + GAP;
		}
		return new TabBarLayout(List.copyOf(slots), previous, next, new Box(x, ADD_WIDTH), first);
	}

	public Hit hit(double px) {
		if (add.contains(px)) {
			return new Hit(Target.ADD, -1);
		}
		if (previous != null && previous.contains(px)) {
			return new Hit(Target.PREVIOUS, -1);
		}
		if (next != null && next.contains(px)) {
			return new Hit(Target.NEXT, -1);
		}
		for (Slot slot : tabs) {
			if (slot.bounds().contains(px)) {
				return new Hit(slot.close().contains(px) ? Target.CLOSE : Target.SELECT, slot.index());
			}
		}
		return new Hit(Target.NONE, -1);
	}
}
