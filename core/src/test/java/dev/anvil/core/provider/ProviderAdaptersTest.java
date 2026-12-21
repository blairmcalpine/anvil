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
}
