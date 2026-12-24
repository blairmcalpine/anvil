package dev.anvil.mod.ui;

/**
 * Where everything on the Model screen goes, for any scaled window size. Rows stack from the top and the
 * bottom, and the list takes what is left.
 */
public record ModelScreenLayout(
		Rect provider,
		Rect baseUrl,
		Rect apiKey,
		Rect reveal,
		Rect load,
		Rect search,
		Rect list,
		Rect details,
		Rect notice,
		Rect effort,
		Rect contextDown,
		Rect context,
		Rect contextUp,
		Rect save,
		Rect back
) {
	public static final int ROW_HEIGHT = 12;
	private static final int MAX_WIDTH = 460;
	/** From this width the details sit beside the list instead of under it. */
	private static final int SIDE_BY_SIDE_WIDTH = 400;
	private static final int FIELD_HEIGHT = 18;
	private static final int GAP = 4;

	public record Rect(int x, int y, int width, int height) {
		public int right() {
			return x + width;
		}

		public int bottom() {
			return y + height;
		}

		public boolean contains(double px, double py) {
			return px >= x && px < right() && py >= y && py < bottom();
		}
	}

	public static ModelScreenLayout of(int screenWidth, int screenHeight) {
		int width = Math.min(MAX_WIDTH, screenWidth - 16);
		int x = (screenWidth - width) / 2;
		int right = x + width;

		Rect provider = new Rect(x, 15, 100, FIELD_HEIGHT);
		Rect baseUrl = new Rect(provider.right() + GAP, 15, width - 100 - GAP, FIELD_HEIGHT);
		Rect load = new Rect(right - 56, 35, 56, FIELD_HEIGHT);
		Rect reveal = new Rect(load.x() - GAP - 40, 35, 40, FIELD_HEIGHT);
		Rect apiKey = new Rect(x, 35, reveal.x() - GAP - x, FIELD_HEIGHT);
		Rect search = new Rect(x, 55, width, FIELD_HEIGHT);

		Rect save = new Rect(x, screenHeight - 22, 110, FIELD_HEIGHT);
		Rect back = new Rect(save.right() + GAP, save.y(), 60, FIELD_HEIGHT);
		int controls = screenHeight - 42;
		Rect effort = new Rect(x, controls, 96, FIELD_HEIGHT);
		Rect contextDown = new Rect(effort.right() + GAP, controls, 16, FIELD_HEIGHT);
		Rect contextUp = new Rect(right - 16, controls, 16, FIELD_HEIGHT);
		Rect context = new Rect(contextDown.right(), controls, contextUp.x() - contextDown.right(), FIELD_HEIGHT);
		Rect notice = new Rect(x, controls - 11, width, 10);

		int listTop = 76;
		int above = notice.y() - 2;
		Rect list;
		Rect details;
		if (width >= SIDE_BY_SIDE_WIDTH) {
			list = new Rect(x, listTop, width * 55 / 100, above - listTop);
			details = new Rect(list.right() + 8, listTop, right - list.right() - 8, above - listTop);
		} else {
			details = new Rect(x, above - 22, width, 22);
			list = new Rect(x, listTop, width, details.y() - 2 - listTop);
		}
		return new ModelScreenLayout(provider, baseUrl, apiKey, reveal, load, search, list, details, notice,
				effort, contextDown, context, contextUp, save, back);
	}

	public int visibleRows() {
		return Math.max(1, list.height() / ROW_HEIGHT);
	}
}
