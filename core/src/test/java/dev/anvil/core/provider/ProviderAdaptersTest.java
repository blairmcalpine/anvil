package dev.anvil.core.provider;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderAdaptersTest {

	@Test
	void resolvesDefaultBaseUrlsAndApiKeyRequirements() {
		assertEquals("https://openrouter.ai/api/v1", new ProviderConfig("openrouter", "", "k", "m", 30).resolvedBaseUrl());
		assertEquals("https://api.groq.com/openai/v1", new ProviderConfig("groq", "", "k", "m", 30).resolvedBaseUrl());
		assertEquals("http://localhost:11434/v1", new ProviderConfig("ollama", "", "", "llama3", 30).resolvedBaseUrl());
		assertEquals("https://example.com/v1", new ProviderConfig("openai-compatible", "https://example.com/v1///", "", "m", 30).resolvedBaseUrl());

		assertFalse(new ProviderConfig("ollama", "", "", "llama3", 30).requiresApiKey());
		assertFalse(new ProviderConfig("openai-compatible", "http://localhost:1234/v1", "", "m", 30).requiresApiKey());
		assertTrue(new ProviderConfig("openai", "", "", "gpt-4.1", 30).requiresApiKey());
	}

	@Test
	void geminiEncodesModelAndOmitsApiKeyFromUri() {
		GeminiProvider provider = new GeminiProvider(
				new ProviderConfig("gemini", "", "secret key", "models/gemini 2.5", 30)
		);
		URI uri = provider.buildEndpointUri();
		assertFalse(uri.toString().contains("secret"));
		assertFalse(uri.toString().contains("?key="));
		assertTrue(uri.toString().contains("models%2Fgemini%202.5:generateContent"));
	}

	@Test
	void anthropicAndGeminiMergeConsecutiveToolResults() {
		List<Message> messages = List.of(
				Message.user("Check both"),
				Message.assistant(List.of(
						new ContentBlock.ToolCall("c1", "get_state", new JsonObject()),
						new ContentBlock.ToolCall("c2", "scan_blocks", new JsonObject())
				)),
				Message.toolResult("c1", "get_state", "ok", false),
				Message.toolResult("c2", "scan_blocks", "stone", false)
		);
		LlmRequest req = new LlmRequest("Be helpful", messages, List.of(), 512);

		AnthropicProvider anthropic = new AnthropicProvider(new ProviderConfig("anthropic", "", "k", "claude", 30));
		JsonArray anthropicMsgs = anthropic.buildRequestBody(req).getAsJsonArray("messages");
		assertEquals(3, anthropicMsgs.size());
		assertEquals(2, anthropicMsgs.get(2).getAsJsonObject().getAsJsonArray("content").size());

		GeminiProvider gemini = new GeminiProvider(new ProviderConfig("gemini", "", "k", "gemini", 30));
		JsonObject geminiBody = gemini.buildRequestBody(req);
		assertEquals(512, geminiBody.getAsJsonObject("generationConfig").get("maxOutputTokens").getAsInt());
		JsonArray geminiContents = geminiBody.getAsJsonArray("contents");
		assertEquals(3, geminiContents.size());
		assertEquals(2, geminiContents.get(2).getAsJsonObject().getAsJsonArray("parts").size());
	}

	@Test
	void openAiParsesToolCallAndRejectsEmptyChoices() {
		OpenAiCompatibleProvider provider = new OpenAiCompatibleProvider(
				new ProviderConfig("openai", "", "k", "gpt-4.1", 30)
		);

		String raw = """
				{
				"choices": [{
					"finish_reason": "tool_calls",
					"message": {
					"content": "Checking...",
					"tool_calls": [{
						"id": "call_1",
						"function": { "name": "look_at", "arguments": "{\\"x\\":1,\\"y\\":64,\\"z\\":2}" }
					}]
					}
				}],
				"usage": { "prompt_tokens": 10, "completion_tokens": 5 }
				}
				""";
		LlmResponse response = provider.parseResponse(raw);
		assertEquals("tool_calls", response.stopReason());
		assertEquals(2, response.blocks().size());
		assertEquals(10, response.usage().inputTokens());
		assertEquals(5, response.usage().outputTokens());

		assertThrows(IllegalStateException.class, () -> provider.parseResponse("{\"choices\":[]}"));
		assertThrows(IllegalStateException.class, () -> provider.parseResponse("not-json"));
	}

	@Test
	void truncatesHugeErrorBodies() {
		String huge = "E".repeat(2_000);
		String truncated = ProviderHttpHelper.truncateBody(huge);
		assertTrue(truncated.length() < 600);
		assertTrue(truncated.contains("[truncated]"));
	}

	@Test
	void serializesToolResultImagesAcrossAllProviders() {
		ContentBlock.Image shot = new ContentBlock.Image("image/jpeg", "YWJj");
		List<Message> messages = List.of(
				Message.user("What do you see?"),
				Message.assistant(List.of(new ContentBlock.ToolCall("c1", "capture_screenshot", new JsonObject()))),
				Message.toolResult("c1", "capture_screenshot", "Captured 1024x576", false, List.of(shot))
		);
		LlmRequest req = new LlmRequest("Be helpful", messages, List.of(), 512);

		OpenAiCompatibleProvider openai = new OpenAiCompatibleProvider(new ProviderConfig("openai", "", "k", "gpt-4.1", 30));
		JsonArray openAiMsgs = openai.buildRequestBody(req).getAsJsonArray("messages");
		assertEquals(5, openAiMsgs.size()); // system, user, assistant, tool, follow-up user image
		JsonObject imgPart = openAiMsgs.get(4).getAsJsonObject().getAsJsonArray("content").get(0).getAsJsonObject();
		assertEquals("image_url", imgPart.get("type").getAsString());
		assertEquals("data:image/jpeg;base64,YWJj", imgPart.getAsJsonObject("image_url").get("url").getAsString());

		AnthropicProvider anthropic = new AnthropicProvider(new ProviderConfig("anthropic", "", "k", "claude", 30));
		JsonArray anthropicContent = anthropic.buildRequestBody(req)
				.getAsJsonArray("messages").get(2).getAsJsonObject().getAsJsonArray("content");
		assertEquals(2, anthropicContent.size());
		assertEquals("image", anthropicContent.get(1).getAsJsonObject().get("type").getAsString());
		assertEquals("YWJj", anthropicContent.get(1).getAsJsonObject().getAsJsonObject("source").get("data").getAsString());

		GeminiProvider gemini = new GeminiProvider(new ProviderConfig("gemini", "", "k", "gemini", 30));
		JsonArray geminiParts = gemini.buildRequestBody(req)
				.getAsJsonArray("contents").get(2).getAsJsonObject().getAsJsonArray("parts");
		assertEquals(2, geminiParts.size());
		assertEquals("YWJj", geminiParts.get(1).getAsJsonObject().getAsJsonObject("inlineData").get("data").getAsString());
	}
}
