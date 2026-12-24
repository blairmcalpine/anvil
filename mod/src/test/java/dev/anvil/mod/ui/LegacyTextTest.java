package dev.anvil.mod.ui;

import net.minecraft.client.StringSplitter;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;
import net.minecraft.util.StringDecomposer;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LegacyTextTest {

	/** Every glyph one unit wide, so the wrap width counts characters. */
	private final StringSplitter splitter = new StringSplitter((codePoint, style) -> 1);

	@Test
	void aStyleOpenAtALineBreakStillEndsWhereItWasClosed() {
		String markdown = MarkdownFormatter.toMinecraft("**bold words that wrap** then plain");

		assertEquals(List.of("BOLD WORDS", "THAT WRAP", "then plain"), wrap(markdown, 11));
	}

	/** Bold characters are reported in upper case. */
	private List<String> wrap(String legacy, int width) {
		return splitter.splitLines(LegacyText.styled(legacy), width, Style.EMPTY).stream()
				.map(LegacyTextTest::describe)
				.toList();
	}

	private static String describe(FormattedText line) {
		StringBuilder out = new StringBuilder();
		StringDecomposer.iterateFormatted(line, Style.EMPTY, (index, style, codePoint) -> {
			out.appendCodePoint(style.isBold() ? Character.toUpperCase(codePoint) : codePoint);
			return true;
		});
		return out.toString();
	}
}
