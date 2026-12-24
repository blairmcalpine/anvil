package dev.anvil.mod.ui;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.util.StringDecomposer;

/**
 * Resolves {@code §} codes into styles before text is wrapped. Wrapping the codes themselves makes a style
 * that is still open at a line break the new base style, so {@code §r} can no longer turn it off and bold
 * or code colour runs on through the rest of the paragraph.
 */
final class LegacyText {

	private LegacyText() {}

	static Component styled(String legacy) {
		MutableComponent out = Component.empty();
		StringBuilder run = new StringBuilder();
		Style[] runStyle = {Style.EMPTY};
		StringDecomposer.iterateFormatted(legacy, Style.EMPTY, (index, style, codePoint) -> {
			if (!style.equals(runStyle[0])) {
				append(out, run, runStyle[0]);
				runStyle[0] = style;
			}
			run.appendCodePoint(codePoint);
			return true;
		});
		append(out, run, runStyle[0]);
		return out;
	}

	private static void append(MutableComponent out, StringBuilder run, Style style) {
		if (!run.isEmpty()) {
			out.append(Component.literal(run.toString()).setStyle(style));
			run.setLength(0);
		}
	}
}
