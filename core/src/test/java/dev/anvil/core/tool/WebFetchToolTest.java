package dev.anvil.core.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebFetchToolTest {

	@ParameterizedTest
	@ValueSource(strings = {
			"",
			"   ",
			"file:///etc/passwd",
			"ftp://example.com/file.txt",
			"javascript:alert(1)",
			"http://localhost/admin",
			"https://localhost:8080/status",
			"http://foo.localhost/secret",
			"http://127.0.0.1/",
			"http://127.0.0.1:8080/api",
			"http://10.0.0.1/internal",
			"http://169.254.169.254/latest/meta-data/",
			"http://172.16.0.1/private",
			"http://192.168.1.1/router",
			"http://0.0.0.0/",
				"http://[::1]/",
				"http://[::ffff:127.0.0.1]/",
				"http://100.64.0.1/"
	})
	void validateUrlRejectsDisallowedTargets(String url) {
		assertThrows(IllegalArgumentException.class, () -> WebFetchTool.validateUrl(url));
	}

	@Test
	void htmlToTextStripsScriptsStylesTagsAndDecodesEntities() {
		String html = """
				<!DOCTYPE html>
				<html>
				<head>
					<title>Oak Cabin</title>
					<style>body { color: red; }</style>
					<script>alert('ignore me');</script>
				</head>
				<body>
					<!-- hidden comment -->
					<h1>Oak&nbsp;Cabin</h1>
					<p>Use <strong>oak_planks</strong> &amp; &lt;oak_stairs&gt; for &quot;roof&#39;s&quot; trim.</p>
				</body>
				</html>
				""";

		String text = WebFetchTool.htmlToText(html);
		assertEquals(
				"Oak Cabin\n\nOak Cabin\n\nUse oak_planks & <oak_stairs> for \"roof's\" trim.",
				text
		);
	}

	@Test
	void htmlToTextCollapsesWhitespaceAndHandlesEmptyInput() {
		assertEquals("", WebFetchTool.htmlToText(null));
		assertEquals("", WebFetchTool.htmlToText(""));
		String messy = "<div>  Hello   \t  world  </div><div><br><br><br>Next</div>";
		String text = WebFetchTool.htmlToText(messy);
		assertTrue(text.contains("Hello world"));
		assertTrue(text.contains("Next"));
		assertEquals("Hello world\n\nNext", text);
	}

	@Test
	void longPagesSayWhereToContinue() {
		assertEquals("abc", WebFetchTool.page("abc", 0, 10));
		assertTrue(WebFetchTool.page("abcdefgh", 0, 3).contains("offset=3"));
		assertTrue(WebFetchTool.page("abcdefgh", 6, 3).startsWith("gh"));
	}
}
