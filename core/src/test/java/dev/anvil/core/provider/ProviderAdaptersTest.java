package dev.anvil.core.provider;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.tool.ToolRegistry;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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
	void anthropicAcceptsCallIdsFromOtherProviders() {
		List<Message> history = List.of(
				Message.user("look"),
				Message.assistant(List.of(
						new ContentBlock.ToolCall("functions.look:0", "look", new JsonObject()),
						new ContentBlock.ToolCall("functions_look:0", "look", new JsonObject()),
						new ContentBlock.ToolCall("toolu_01A-b", "look", new JsonObject()))),
				Message.toolResult("functions.look:0", "look", "a", false),
				Message.toolResult("functions_look:0", "look", "b", false),
				Message.toolResult("toolu_01A-b", "look", "c", false));
		JsonArray messages = new AnthropicProvider(new ProviderConfig("anthropic", "", "k", "claude-sonnet-5-6", 5))
				.buildRequestBody(new LlmRequest("", history, List.of(), 64)).getAsJsonArray("messages");

		Set<String> ids = new HashSet<>();
		for (int i = 0; i < 3; i++) {
			String sent = messages.get(1).getAsJsonObject().getAsJsonArray("content").get(i)
					.getAsJsonObject().get("id").getAsString();
			assertTrue(sent.matches("[a-zA-Z0-9_-]+"), sent);
			assertEquals(sent, messages.get(2).getAsJsonObject().getAsJsonArray("content").get(i)
					.getAsJsonObject().get("tool_use_id").getAsString());
			ids.add(sent);
		}
		assertEquals(3, ids.size());
		assertTrue(ids.contains("toolu_01A-b"));
	}

	@Test
	void openRouterSendsGeminiItsReasoningBack() {
		var acc = new OpenAiCompatibleProvider.OpenAiStreamAccumulator(null, "openrouter:google/gemini-3.8-flash");
		acc.accept("{\"choices\":[{\"delta\":{\"reasoning_details\":[{\"type\":\"reasoning.text\",\"text\":\"Pl\",\"index\":0}]}}]}");
		acc.accept("{\"choices\":[{\"delta\":{\"reasoning_details\":[{\"type\":\"reasoning.text\",\"text\":\"an\",\"index\":0,"
				+ "\"signature\":\"S\"},{\"type\":\"reasoning.encrypted\",\"data\":\"E\",\"index\":1}]}}]}");
		acc.accept("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"look\"}}]},"
				+ "\"finish_reason\":\"tool_calls\"}]}");
		LlmRequest request = new LlmRequest("", List.of(
				Message.user("look"), Message.assistant(acc.build().blocks()),
				Message.toolResult("c1", "look", "ok", false)), List.of(), 64);

		assertEquals("[{\"type\":\"reasoning.text\",\"text\":\"Plan\",\"index\":0,\"signature\":\"S\"},"
						+ "{\"type\":\"reasoning.encrypted\",\"data\":\"E\",\"index\":1}]",
				openRouter("google/gemini-3.8-flash", request).get("reasoning_details").toString());
		assertFalse(openRouter("anthropic/claude-sonnet-5.6", request).has("reasoning_details"));
	}

	private static JsonObject openRouter(String model, LlmRequest request) {
		return new OpenAiCompatibleProvider(new ProviderConfig("openrouter", "", "k", model, 5))
				.buildRequestBody(request).getAsJsonArray("messages").get(1).getAsJsonObject();
	}

	@Test
	void geminiOverflowIsRecognised() {
		assertEquals(ProviderException.ErrorKind.CONTEXT_OVERFLOW, ErrorClassifier.classifyStatusAndBody(400,
				"The input token count (1200000) exceeds the maximum number of tokens allowed (1048576)."));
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
				Message.assistant(List.of(new ContentBlock.ToolCall("c1", "render_region", new JsonObject()))),
				Message.toolResult("c1", "render_region", "Rendered 1024x576", false, List.of(shot))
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

	@Test
	void geminiRoundTripsThoughtSignatureOnFunctionCalls() {
		GeminiProvider gemini = new GeminiProvider(new ProviderConfig("gemini", "", "k", "gemini-2.5-flash", 30));
		String raw = """
				{
				"candidates": [{
					"finishReason": "STOP",
					"content": {
					"parts": [{
						"functionCall": { "name": "render_region", "args": {} },
						"thoughtSignature": "sig_abc123"
					}]
					}
				}]
				}
				""";
		LlmResponse response = gemini.parseResponse(raw);
		ContentBlock.ToolCall call = (ContentBlock.ToolCall) response.blocks().get(0);
		assertEquals("sig_abc123", call.thoughtSignature());

		LlmRequest followUp = new LlmRequest(
				"Be helpful",
				List.of(
						Message.user("Look around"),
						Message.assistant(List.of(call)),
						Message.toolResult(call.id(), call.name(), "ok", false)
				),
				List.of(),
				512
		);
		JsonObject modelPart = gemini.buildRequestBody(followUp)
				.getAsJsonArray("contents").get(1).getAsJsonObject()
				.getAsJsonArray("parts").get(0).getAsJsonObject();
		assertEquals("sig_abc123", modelPart.get("thoughtSignature").getAsString());
	}

	@Test
	void enforcesProviderSpecRulesForParallelImagesThoughtsEmptySchemasAndMaxTokens() {
		ContentBlock.Image shot = new ContentBlock.Image("image/jpeg", "YWJj");
		List<Message> parallelWithImage = List.of(
				Message.user("Look and check"),
				Message.assistant(List.of(
						new ContentBlock.ToolCall("c1", "render_region", new JsonObject()),
						new ContentBlock.ToolCall("c2", "get_player_state", new JsonObject())
				)),
				Message.toolResult("c1", "render_region", "ok", false, List.of(shot)),
				Message.toolResult("c2", "get_player_state", "hp=20", false)
		);
		JsonObject emptySchema = new JsonObject();
		emptySchema.addProperty("type", "object");
		emptySchema.add("properties", new JsonObject());
		ToolRegistry.ToolSpec emptySpec = new ToolRegistry.ToolSpec("get_player_state", "state", emptySchema);
		LlmRequest req = new LlmRequest("sys", parallelWithImage, List.of(emptySpec), 512);

		// Anthropic: both tool_result blocks MUST precede sibling image block.
		AnthropicProvider anthropic = new AnthropicProvider(new ProviderConfig("anthropic", "", "k", "claude", 30));
		JsonArray anthContent = anthropic.buildRequestBody(req)
				.getAsJsonArray("messages").get(2).getAsJsonObject().getAsJsonArray("content");
		assertEquals("tool_result", anthContent.get(0).getAsJsonObject().get("type").getAsString());
		assertEquals("tool_result", anthContent.get(1).getAsJsonObject().get("type").getAsString());
		assertEquals("image", anthContent.get(2).getAsJsonObject().get("type").getAsString());

		// Gemini: both functionResponse parts precede inlineData, and empty parameters schema is omitted.
		GeminiProvider gemini = new GeminiProvider(new ProviderConfig("gemini", "", "k", "gemini-2.5-flash", 30));
		JsonObject geminiBody = gemini.buildRequestBody(req);
		JsonArray gemParts = geminiBody.getAsJsonArray("contents").get(2).getAsJsonObject().getAsJsonArray("parts");
		assertTrue(gemParts.get(0).getAsJsonObject().has("functionResponse"));
		assertTrue(gemParts.get(1).getAsJsonObject().has("functionResponse"));
		assertTrue(gemParts.get(2).getAsJsonObject().has("inlineData"));
		JsonObject decl = geminiBody.getAsJsonArray("tools").get(0).getAsJsonObject()
				.getAsJsonArray("functionDeclarations").get(0).getAsJsonObject();
		assertFalse(decl.has("parameters"));

		// Gemini: thought:true parts are skipped.
		String withThought = """
				{ "candidates": [{ "finishReason": "STOP", "content": { "parts": [
					{ "thought": true, "text": "internal thinking" },
					{ "text": "final answer" }
				]}}]}
				""";
		LlmResponse parsed = gemini.parseResponse(withThought);
		assertEquals(1, parsed.blocks().size());
		assertEquals("final answer", ((ContentBlock.Text) parsed.blocks().get(0)).text());

		// OpenAI uses max_completion_tokens; compatible endpoints keep max_tokens.
		OpenAiCompatibleProvider openai = new OpenAiCompatibleProvider(new ProviderConfig("openai", "", "k", "gpt-5", 30));
		JsonObject openAiBody = openai.buildRequestBody(req);
		assertTrue(openAiBody.has("max_completion_tokens"));
		assertFalse(openAiBody.has("max_tokens"));

		OpenAiCompatibleProvider ollama = new OpenAiCompatibleProvider(new ProviderConfig("ollama", "", "", "qwen3", 30));
		JsonObject ollamaBody = ollama.buildRequestBody(req);
		assertTrue(ollamaBody.has("max_tokens"));
		assertFalse(ollamaBody.has("max_completion_tokens"));
	}
}
