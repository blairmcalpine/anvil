package dev.anvil.mod.ui;

/**
 * Where the transcript is scrolled. It either follows the newest row or holds its distance from the top,
 * so text streaming in below does not move what the player is reading.
 */
public final class ScrollPosition {

	private boolean following = true;
	private int topPx;
	private int maxPx;

	/** Call with the current overflow before drawing. Returns the distance scrolled from the top. */
	public int resolve(int maxScrollPx) {
		maxPx = Math.max(0, maxScrollPx);
		moveTo(following ? maxPx : topPx);
		return topPx;
	}

	/** Positive moves toward newer rows. */
	public void scrollBy(int deltaPx) {
		moveTo(topPx + deltaPx);
	}

	/** Jumps to a distance above the newest row. */
	public void setOffsetFromBottom(int offsetPx) {
		moveTo(maxPx - offsetPx);
	}

	public void follow() {
		following = true;
		topPx = maxPx;
	}

	/** Distance from the top as of the last frame. */
	public int top() {
		return topPx;
	}

	public boolean isFollowing() {
		return following;
	}

	private void moveTo(int top) {
		topPx = Math.max(0, Math.min(maxPx, top));
		following = topPx == maxPx;
	}
}
