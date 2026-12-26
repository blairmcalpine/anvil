package dev.anvil.mod.ui;

import dev.anvil.core.provider.Effort;
import dev.anvil.core.provider.ModelCatalogLoader;
import dev.anvil.core.provider.ModelInfo;
import dev.anvil.mod.bridge.AnvilRuntime;
import dev.anvil.mod.config.AnvilConfig;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;

/**
 * Picks the provider, model, effort, and context size. The model list loads in the background and is
 * polled each frame; typing an ID works whether or not it loads.
 */
public final class ModelScreen extends Screen {

	private static final int COLOR_BG = 0xCC121417;
	private static final int COLOR_PANEL = 0xE61C2026;
	private static final int COLOR_TEXT = 0xFFFFFFFF;
	private static final int COLOR_MUTED = 0xFF9AA5B4;
	private static final int COLOR_ERROR = 0xFFF87171;
	private static final int COLOR_NOTICE = 0xFFFDE047;
	private static final int COLOR_CURRENT = 0xFF60A5FA;
	private static final int COLOR_HIGHLIGHT = 0xFF1E3A4F;
	private static final ModelCatalogLoader.State NO_LIST =
			new ModelCatalogLoader.State(ModelCatalogLoader.Status.IDLE, List.of(), "");

	/** Shared, so lists stay cached while the game runs. */
	private static final ModelCatalogLoader LOADER = new ModelCatalogLoader();

	private final AnvilRuntime runtime;
	private final Screen parent;
	private final ModelDraft draft;
	private ModelScreenLayout layout;
	private ModelCatalogLoader.State appliedState;
	/** The address the loader's state is about, so a list is never shown under another provider. */
	private String listEndpoint = "";
	private boolean started;
	private boolean revealKey;
	/** Whether the key box holds the key itself, rather than the masked form of a saved one. */
	private boolean keyEditable;
	/** True while the screen itself writes to the key box, which must not count as typing. */
	private boolean syncingKey;
	private String query = "";
	private String error = "";
	private int highlight;
	private int offset;
	/** Where the rows start, below any loading or error message. */
	private int rowsTop;

	private EditBox baseUrlBox;
	private EditBox keyBox;
	private EditBox searchBox;
	private Button effortButton;
	private Button loadButton;

	public ModelScreen(AnvilRuntime runtime, Screen parent) {
		super(Minecraft.getInstance(), Minecraft.getInstance().font, Component.literal("Anvil Model"));
		this.runtime = runtime;
		this.parent = parent;
		this.draft = new ModelDraft(runtime.currentConfig());
	}

	/** The clickable model and effort shown on other screens. */
	public static Button headerButton(
			Font font, int x, int y, int maxWidth, AnvilRuntime runtime, Screen parent) {
		AnvilConfig config = runtime.currentConfig();
		String arrow = " ▾";
		// The arrow is added after clipping, so a long model name cannot cut it off.
		String label = clip(font, config.model() + " · " + config.effectiveEffort().label(),
				maxWidth - 10 - font.width(arrow)) + arrow;
		return Button.builder(Component.literal(label),
						b -> Minecraft.getInstance().gui.setScreen(new ModelScreen(runtime, parent)))
				.bounds(x, y, Math.min(maxWidth, font.width(label) + 10), 18)
				.build();
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	protected void init() {
		layout = ModelScreenLayout.of(this.width, this.height);
		rowsTop = layout.list().y();

		addRenderableWidget(button("◂▸ " + draft.providerName(), layout.provider(), () -> {
			draft.nextProvider();
			query = "";
			revealKey = false;
			error = "";
			highlight = 0;
			offset = 0;
			loadModels(false);
			rebuildWidgets();
		}));

		baseUrlBox = box(layout.baseUrl(), draft.baseUrl(), "Base URL", 256);
		baseUrlBox.setResponder(this::baseUrlChanged);

		keyBox = new EditBox(this.font, layout.apiKey().x(), layout.apiKey().y(), layout.apiKey().width(),
				layout.apiKey().height(), Component.literal("API key"));
		keyBox.setMaxLength(512);
		keyBox.addFormatter((text, start) -> FormattedCharSequence.forward(
				keyEditable && !revealKey ? "•".repeat(text.length()) : text, Style.EMPTY));
		showKey();
		keyBox.setResponder(value -> {
			if (!syncingKey) {
				draft.setApiKey(value);
				stopList();
			}
		});
		addRenderableWidget(keyBox);

		addRenderableWidget(button(revealKey ? "Hide" : "Show", layout.reveal(), () -> {
			revealKey = !revealKey;
			rebuildWidgets();
		}));
		loadButton = addRenderableWidget(button("Load", layout.load(), () -> loadModels(true)));

		searchBox = box(layout.search(), query, "Search, or type a model ID and press Enter", 200);
		searchBox.setResponder(value -> {
			query = value;
			highlight = 0;
			offset = 0;
		});
		setInitialFocus(searchBox);

		effortButton = addRenderableWidget(button("Effort", layout.effort(), draft::cycleEffort));
		addRenderableWidget(button("-", layout.contextDown(), () -> draft.stepContext(-1)));
		addRenderableWidget(button("+", layout.contextUp(), () -> draft.stepContext(1)));
		addRenderableWidget(button("Save", layout.save(), this::save));
		addRenderableWidget(button("Back", layout.back(), this::onClose));

		if (!started) {
			started = true;
			loadModels(false);
		}
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		ModelCatalogLoader.State state = listState();
		if (state != appliedState) {
			appliedState = state;
			draft.catalog(state.models());
		}
		effortButton.setMessage(Component.literal("Effort: " + draft.effort().label()));
		effortButton.active = draft.effortAdjustable();
		loadButton.setMessage(Component.literal(state.status() == ModelCatalogLoader.Status.LOADED
				? "Refresh"
				: "Load"));

		graphics.fill(0, 0, this.width, this.height, COLOR_BG);
		graphics.centeredText(this.font, "Model", this.width / 2, 4, COLOR_TEXT);
		drawList(graphics, state);
		drawDetails(graphics);
		drawContext(graphics);
		drawNotice(graphics);
		super.extractRenderState(graphics);
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		if (event.isLeftMouse() && layout.list().contains(event.x(), event.y())) {
			List<ModelList.Row> rows = rows();
			int index = offset + (int) Math.floor((event.y() - rowsTop) / ModelScreenLayout.ROW_HEIGHT);
			if (event.y() >= rowsTop && index < rows.size()) {
				highlight = index;
				pick(rows.get(index));
			}
			return true;
		}
		return super.mouseClicked(event, doubleClick);
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		if (!layout.list().contains(mouseX, mouseY)) {
			return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
		}
		offset = ModelList.clampOffset(
				offset - (int) Math.signum(scrollY) * 3, visibleRows(), rows().size());
		return true;
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		// Arrows move through the list rather than between widgets.
		if (event.isUp() || event.isDown()) {
			List<ModelList.Row> rows = rows();
			if (!rows.isEmpty()) {
				highlight = Math.clamp(highlight + (event.isDown() ? 1 : -1), 0, rows.size() - 1);
				offset = ModelList.scrollTo(offset, highlight, visibleRows(), rows.size());
			}
			return true;
		}
		if (event.isConfirmation() && getFocused() == searchBox) {
			List<ModelList.Row> rows = rows();
			if (highlight < rows.size()) {
				pick(rows.get(highlight));
			}
			return true;
		}
		if (event.isConfirmation() && (getFocused() == keyBox || getFocused() == baseUrlBox)) {
			loadModels(true);
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public void onClose() {
		Minecraft.getInstance().gui.setScreen(parent);
	}

	@Override
	public void removed() {
		stopList();
		// Opening the screen again should load again.
		started = false;
	}

	private void pick(ModelList.Row row) {
		draft.select(row.id(), row.info());
		error = "";
		if (row.typed()) {
			searchBox.setValue("");
		}
	}

	private void loadModels(boolean refresh) {
		if (draft.listProblem() != null) {
			stopList();
			return;
		}
		listEndpoint = draft.endpoint();
		LOADER.load(draft.connection(), refresh);
	}

	private void stopList() {
		LOADER.cancel();
		listEndpoint = "";
	}

	private ModelCatalogLoader.State listState() {
		return listEndpoint.equals(draft.endpoint()) ? LOADER.state() : NO_LIST;
	}

	private void baseUrlChanged(String url) {
		String before = draft.endpoint();
		draft.setBaseUrl(url);
		if (!before.equals(draft.endpoint())) {
			stopList();
			showKey();
		}
	}

	/** A saved key is shown masked and read-only until revealed, so it cannot be half edited unseen. */
	private void showKey() {
		String key = draft.apiKey();
		keyEditable = revealKey || key.isEmpty();
		syncingKey = true;
		keyBox.setValue(keyEditable ? key : "••••••" + key.substring(key.length() - Math.min(4, key.length())));
		keyBox.setEditable(keyEditable);
		keyBox.setHint(Component.literal(draft.connection().requiresApiKey() ? "API key" : "API key (optional)"));
		syncingKey = false;
	}

	private List<ModelList.Row> rows() {
		return ModelList.rows(listState().models(), draft.recentIds(), draft.model(), query);
	}

	private void save() {
		error = draft.saveProblem();
		if (error == null) {
			error = runtime.switchModel(draft.applyTo(runtime.currentConfig()));
		}
		if (error == null) {
			error = "";
			onClose();
		}
	}

	private void drawList(GuiGraphicsExtractor graphics, ModelCatalogLoader.State state) {
		ModelScreenLayout.Rect area = layout.list();
		graphics.fill(area.x(), area.y(), area.right(), area.bottom(), COLOR_PANEL);

		String problem = draft.listProblem();
		String status = problem != null ? problem : switch (state.status()) {
			case LOADING -> "Loading models...";
			case FAILED -> state.error() + " You can still type a model ID.";
			case LOADED -> state.models().isEmpty() ? "No models listed. Type a model ID." : "";
			case IDLE -> "Press Load to list models.";
		};
		rowsTop = area.y();
		if (!status.isEmpty()) {
			// Leaves at least one row to pick from.
			rowsTop = drawWrapped(graphics, status, area.x() + 3, area.y() + 3, area.width() - 6,
					area.bottom() - ModelScreenLayout.ROW_HEIGHT,
					state.status() == ModelCatalogLoader.Status.FAILED ? COLOR_ERROR : COLOR_MUTED);
		}

		List<ModelList.Row> rows = rows();
		offset = ModelList.clampOffset(offset, visibleRows(), rows.size());
		highlight = Math.clamp(highlight, 0, Math.max(0, rows.size() - 1));
		int y = rowsTop;
		for (int i = offset; i < rows.size() && i < offset + visibleRows(); i++) {
			ModelList.Row row = rows.get(i);
			if (i == highlight) {
				graphics.fill(area.x(), y, area.right(), y + ModelScreenLayout.ROW_HEIGHT, COLOR_HIGHLIGHT);
			}
			boolean current = !row.typed() && row.id().equals(draft.model());
			String mark = current ? "● " : row.recent() ? "○ " : "  ";
			graphics.text(this.font, clip(this.font, mark + row.label(), area.width() - 6), area.x() + 3, y + 2,
					current ? COLOR_CURRENT : row.typed() ? COLOR_MUTED : COLOR_TEXT, false);
			y += ModelScreenLayout.ROW_HEIGHT;
		}
	}

	private int visibleRows() {
		return Math.max(1, (layout.list().bottom() - rowsTop) / ModelScreenLayout.ROW_HEIGHT);
	}

	private void drawDetails(GuiGraphicsExtractor graphics) {
		ModelScreenLayout.Rect area = layout.details();
		ModelInfo info = draft.listed();
		String window = draft.windowKnown() ? ModelDraft.tokens(draft.limits().contextWindow()) : "unknown";
		boolean outputKnown = draft.windowKnown() || info != null && info.maxOutputTokens() > 0;
		String output = outputKnown ? ModelDraft.tokens(draft.limits().maxOutputTokens()) : "unknown";
		String images = info == null || info.images() == null ? "unknown" : info.images() ? "yes" : "no";
		String price = info == null || info.price() == null ? "" : info.price();

		List<String> lines = new ArrayList<>();
		if (area.width() < layout.list().width()) {
			lines.add(info == null ? draft.model() : info.displayName());
			lines.add("Context: " + window);
			lines.add("Max output: " + output);
			lines.add("Images: " + images);
			lines.add(price);
		} else {
			lines.add("Context " + window + " · Output " + output + " · Images " + images);
			lines.add(price.isEmpty() ? draft.model() : price);
		}
		int y = area.y() + 1;
		for (String line : lines) {
			y = drawWrapped(graphics, line, area.x(), y, area.width(), area.bottom(), COLOR_MUTED);
		}
	}

	private void drawContext(GuiGraphicsExtractor graphics) {
		ModelScreenLayout.Rect area = layout.context();
		String label = "Context " + draft.contextLabel();
		if (this.font.width(label) > area.width() - 4) {
			label = draft.contextLabel();
		}
		graphics.centeredText(this.font, clip(this.font, label, area.width() - 4), area.x() + area.width() / 2,
				area.y() + 5, COLOR_TEXT);
	}

	private void drawNotice(GuiGraphicsExtractor graphics) {
		ModelScreenLayout.Rect area = layout.notice();
		boolean failed = !error.isEmpty();
		String adjustment = draft.adjustment();
		String text = failed ? error : adjustment;
		int color = failed ? COLOR_ERROR : COLOR_NOTICE;
		if (text.isEmpty() && runtime.isAnyRunning()) {
			text = "A run is going: Save switches it at its next request.";
			color = COLOR_NOTICE;
		} else if (text.isEmpty()) {
			text = draft.effort() == Effort.DEFAULT && !draft.effortAdjustable()
					? "Effort is not adjustable here. Larger context costs more."
					: "A larger context costs more on every step.";
			color = COLOR_MUTED;
		}
		graphics.text(this.font, clip(this.font, text, area.width()), area.x(), area.y(), color, false);
	}

	/** Draws word-wrapped text down to {@code bottom} and returns the y after it. */
	private int drawWrapped(
			GuiGraphicsExtractor graphics, String text, int x, int y, int width, int bottom, int color) {
		int next = y;
		for (FormattedCharSequence line : this.font.split(Component.literal(text), width)) {
			if (next + 9 > bottom) {
				break;
			}
			graphics.text(this.font, line, x, next, color, false);
			next += 10;
		}
		return next;
	}

	private static String clip(Font font, String text, int width) {
		return font.width(text) <= width ? text : font.plainSubstrByWidth(text, width - font.width("...")) + "...";
	}

	private EditBox box(ModelScreenLayout.Rect area, String value, String hint, int maxLength) {
		EditBox box = new EditBox(this.font, area.x(), area.y(), area.width(), area.height(), Component.literal(hint));
		box.setMaxLength(maxLength);
		box.setValue(value);
		box.setHint(Component.literal(clip(this.font, hint, area.width() - 10)));
		addRenderableWidget(box);
		return box;
	}

	private static Button button(String label, ModelScreenLayout.Rect area, Runnable action) {
		return Button.builder(Component.literal(label), b -> action.run())
				.bounds(area.x(), area.y(), area.width(), area.height())
				.build();
	}
}
