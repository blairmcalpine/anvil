package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MarkdownFormatterTest {

	@Test
	void formatsBoldItalicAndStrikethrough() {
		assertEquals("§r§lhello§r world", MarkdownFormatter.toMinecraft("**hello** world"));
		assertEquals("§r§ohello§r world", MarkdownFormatter.toMinecraft("*hello* world"));
		assertEquals("§r§ohello§r world", MarkdownFormatter.toMinecraft("_hello_ world"));
		assertEquals("§r§mhello§r world", MarkdownFormatter.toMinecraft("~~hello~~ world"));
		assertEquals("§r§l§oboth§r", MarkdownFormatter.toMinecraft("***both***"));
	}

	@Test
	void preservesSnakeCaseIdentifiers() {
		assertEquals("use build_blueprint and oak_planks", MarkdownFormatter.toMinecraft("use build_blueprint and oak_planks"));
	}

	@Test
	void formatsInlineCodeWithoutParsingInnerMarkers() {
		assertEquals("run §bfoo_bar*baz§r now", MarkdownFormatter.toMinecraft("run `foo_bar*baz` now"));
	}

	@Test
	void formatsHeadingsAndBullets() {
		assertEquals("§lTitle§r\n• item one\n• item two", MarkdownFormatter.toMinecraft("## Title\n- item one\n* item two"));
	}

	@Test
	void formatsFencedCodeBlocksWithoutParsingMarkdown() {
		String input = "before\n```java\nint x = a * b;\n```\nafter";
		assertEquals("before\n§7int x = a * b;§r\nafter", MarkdownFormatter.toMinecraft(input));
	}

	@Test
	void leavesUnmatchedMarkersLiteral() {
		assertEquals("hello **world", MarkdownFormatter.toMinecraft("hello **world"));
		assertEquals("a * b", MarkdownFormatter.toMinecraft("a * b"));
	}
}
