package dev.anvil.core.provider;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EffortRequestTest {

	private static final String OPENAI_DONE = "data: {\"type\":\"response.completed\",\"response\":{}}\n\n";
	private static final String CHAT_DONE =
			"data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n";
	private static final String CLAUDE_DONE = "data: {\"type\":\"message_stop\"}\n\n";
	private static final String GEMINI_DONE =
			"data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}\n\n";

	private final List<JsonObject> requests = Collections.synchronizedList(new ArrayList<>());
	private final Deque<Reply> replies = new ArrayDeque<>();
	private HttpServer server;

	private record Reply(int status, String body) {}

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			requests.add(JsonParser.parseString(
					new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject());
			Reply reply = replies.removeFirst();
			byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(reply.status(), body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		server.start();
	}

	@AfterEach
	void stopServer() {
		server.stop(0);
	}

	@Test
	void openAiResponsesSendsTheChosenEffort() throws Exception {
		JsonObject body = send(new OpenAiResponsesProvider(config("openai", "gpt-5.4", Effort.XHIGH)), OPENAI_DONE);
		assertEquals("{\"effort\":\"xhigh\",\"summary\":\"auto\"}", body.get("reasoning").toString());

		body = send(new OpenAiResponsesProvider(config("openai", "gpt-5.4", Effort.NONE)), OPENAI_DONE);
		assertEquals("{\"effort\":\"none\"}", body.get("reasoning").toString());

		body = send(new OpenAiResponsesProvider(config("openai", "gpt-5.4", Effort.DEFAULT)), OPENAI_DONE);
		assertEquals("{\"effort\":\"medium\",\"summary\":\"auto\"}", body.get("reasoning").toString());
	}

	@Test
	void chatCompletionsUsesEachServersField() throws Exception {
		JsonObject body = send(new OpenAiCompatibleProvider(config("openrouter", "a/b", Effort.HIGH)), CHAT_DONE);
		assertEquals("{\"effort\":\"high\"}", body.get("reasoning").toString());
		assertFalse(body.has("reasoning_effort"));

		for (String type : List.of("groq", "ollama")) {
			body = send(new OpenAiCompatibleProvider(config(type, "m", Effort.LOW)), CHAT_DONE);
			assertEquals("low", body.get("reasoning_effort").getAsString());
		}

		body = send(new OpenAiCompatibleProvider(config("groq", "m", Effort.DEFAULT)), CHAT_DONE);
		assertFalse(body.has("reasoning_effort"));
		assertFalse(body.has("reasoning"));
	}

	@Test
	void aRefusedEffortIsDroppedAndTheRunGoesOn() throws Exception {
		replies.add(new Reply(400, "{\"error\":{\"message\":\"reasoning_effort is not supported\"}}"));
		JsonObject body = send(new OpenAiCompatibleProvider(config("groq", "m", Effort.HIGH)), CHAT_DONE);
		assertFalse(body.has("reasoning_effort"));
		assertEquals(2, requests.size());

		requests.clear();
		replies.add(new Reply(400, "{\"error\":{\"message\":\"output_config.effort: unsupported value\"}}"));
		body = send(new AnthropicProvider(config("anthropic", "claude-sonnet-5-6", Effort.MAX)), CLAUDE_DONE);
		assertFalse(body.has("output_config"));
		assertFalse(body.has("thinking"));
		assertEquals(2, requests.size());
	}

	@Test
	void adaptiveClaudeModelsTakeAnEffortLevel() throws Exception {
		JsonObject body = send(
				new AnthropicProvider(config("anthropic", "claude-opus-5-6", Effort.XHIGH)), CLAUDE_DONE);
		assertEquals("{\"type\":\"adaptive\",\"display\":\"summarized\"}", body.get("thinking").toString());
		assertEquals("{\"effort\":\"xhigh\"}", body.get("output_config").toString());

		body = send(new AnthropicProvider(config("anthropic", "claude-opus-4-8", Effort.NONE)), CLAUDE_DONE);
		assertEquals("{\"type\":\"disabled\"}", body.get("thinking").toString());
		assertFalse(body.has("output_config"));

		body = send(new AnthropicProvider(config("anthropic", "claude-opus-5-6", Effort.DEFAULT)), CLAUDE_DONE);
		assertEquals("adaptive", body.getAsJsonObject("thinking").get("type").getAsString());
		assertFalse(body.has("output_config"));
	}

	@Test
	void olderClaudeModelsTakeABudgetThatLeavesRoomForTheReply() throws Exception {
		JsonObject body = send(new AnthropicProvider(config("anthropic", "claude-haiku-4-5", Effort.HIGH)), CLAUDE_DONE);
		assertEquals("{\"type\":\"enabled\",\"budget_tokens\":7168}", body.get("thinking").toString());
		assertFalse(body.has("output_config"));

		body = send(new AnthropicProvider(config("anthropic", "claude-opus-4-5", Effort.LOW)), CLAUDE_DONE);
		assertEquals(4_096, body.getAsJsonObject("thinking").get("budget_tokens").getAsInt());
		assertEquals("{\"effort\":\"low\"}", body.get("output_config").toString());

		body = send(new AnthropicProvider(config("anthropic", "claude-haiku-4-5", Effort.DEFAULT)), CLAUDE_DONE);
		assertFalse(body.has("thinking"));
	}

	@Test
	void geminiUsesLevelsFromThreeAndBudgetsAtTwoPointFive() throws Exception {
		JsonObject body = send(new GeminiProvider(config("gemini", "gemini-3.8-flash", Effort.HIGH)), GEMINI_DONE);
		assertEquals("{\"includeThoughts\":true,\"thinkingLevel\":\"high\"}", thinking(body));

		body = send(new GeminiProvider(config("gemini", "gemini-2.5-flash", Effort.MEDIUM)), GEMINI_DONE);
		assertEquals("{\"includeThoughts\":true,\"thinkingBudget\":8192}", thinking(body));

		body = send(new GeminiProvider(config("gemini", "gemini-2.5-flash", Effort.NONE)), GEMINI_DONE);
		assertEquals("{\"includeThoughts\":false,\"thinkingBudget\":0}", thinking(body));

		body = send(new GeminiProvider(config("gemini", "gemini-3.8-flash", Effort.DEFAULT)), GEMINI_DONE);
		assertEquals("{\"includeThoughts\":true}", thinking(body));
	}

	@Test
	void claudeThinkingDoesNotFollowASwitchToAnotherModel() {
		AnthropicProvider first = new AnthropicProvider(config("anthropic", "claude-opus-5-6", Effort.DEFAULT));
		AnthropicProvider second = new AnthropicProvider(config("anthropic", "claude-sonnet-5-6", Effort.DEFAULT));
		List<Message> start = List.of(Message.user("build"));
		String binding = first.prepare(request(start), true).prefixHash();
		List<Message> midTurn = List.of(
				Message.user("build"),
				Message.assistant(List.of(new ContentBlock.Thinking("plan", "sig", "", binding), call(""))),
				Message.toolResult("call_1", "look", "stone", false));

		assertTrue(first.buildRequestBody(request(midTurn)).toString().contains("\"signature\":\"sig\""));
		assertFalse(second.buildRequestBody(request(midTurn)).toString().contains("\"signature\":\"sig\""));
	}

	@Test
	void geminiSignaturesOnlyReturnToTheModelThatWroteThem() {
		GeminiProvider.GeminiStreamAccumulator reply =
				new GeminiProvider.GeminiStreamAccumulator(StreamListener.NONE, "gemini-3.8-flash");
		reply.accept("{\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"look\"},"
				+ "\"thoughtSignature\":\"c2ln\"}]},\"finishReason\":\"STOP\"}]}");
		List<Message> history = List.of(Message.user("build"), Message.assistant(reply.build().blocks()));

		assertEquals("c2ln", signature("gemini-3.8-flash", history));
		assertEquals("skip_thought_signature_validator", signature("gemini-3.1-pro-preview", history));
		assertEquals("", signature("gemini-2.5-flash", history));
		// A call made by another provider has none, and Gemini 3 would reject the request.
		assertEquals("skip_thought_signature_validator",
				signature("gemini-3.8-flash", List.of(Message.user("build"), Message.assistant(List.of(call(""))))));
	}

	private String signature(String model, List<Message> history) {
		JsonArray contents = new GeminiProvider(config("gemini", model, Effort.DEFAULT))
				.buildRequestBody(request(history))
				.getAsJsonArray("contents");
		JsonObject part = contents.get(1).getAsJsonObject().getAsJsonArray("parts").get(0).getAsJsonObject();
		return part.has("thoughtSignature") ? part.get("thoughtSignature").getAsString() : "";
	}

	private static ContentBlock.ToolCall call(String signature) {
		return new ContentBlock.ToolCall("call_1", "look", new JsonObject(), signature);
	}

	private static String thinking(JsonObject body) {
		return body.getAsJsonObject("generationConfig").get("thinkingConfig").toString();
	}

	private ProviderConfig config(String type, String model, Effort effort) {
		String url = server == null ? "" : "http://127.0.0.1:" + server.getAddress().getPort();
		return new ProviderConfig(type, url, "k", model, 0, effort);
	}

	private static LlmRequest request(List<Message> messages) {
		return new LlmRequest("sys", messages, List.of(), 8_192);
	}

	/** The body of the last request the provider made. */
	private JsonObject send(LlmProvider provider, String reply) throws Exception {
		replies.add(new Reply(200, reply));
		provider.complete(request(List.of(Message.user("hi"))), new AtomicBoolean(), StreamListener.NONE);
		return requests.getLast();
	}
}
