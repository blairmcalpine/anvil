package dev.anvil.core.provider;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.tool.ToolRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Stream endings, real token usage, bad tool arguments, and prompt cache markers. */
@Timeout(10)
class ProviderRecoveryTest {

	private final List<JsonObject> requests = Collections.synchronizedList(new ArrayList<>());

	private record Reply(int status, String body) {}

	@Test
	void streamsThatEndEarlyAreTransientFailures() {
		assertCutOff("anthropic", "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}\n\n");
		assertCutOff("openai-compatible", "data: {\"choices\":[{\"delta\":{\"content\":\"Hal\"}}]}\n\n");
		// Half a tool call must not be read as a model mistake either.
		assertCutOff("openai-compatible", "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
				+ "\"function\":{\"name\":\"fill_box\",\"arguments\":\"{\\\"x\"}}]}}]}\n\n");
		assertCutOff("gemini", "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Hal\"}]}}]}\n\n");
	}

	@Test
	void compatibleServersNeedOnlyOneEndingSignal() throws Exception {
		String text = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n";
		String finish = "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n";
		for (String body : List.of(text + "data: [DONE]\n\n", text + finish)) {
			LlmResponse response = send("openai-compatible", i -> new Reply(200, body));
			assertEquals(List.of(new ContentBlock.Text("hi")), response.blocks());
		}
	}

	@Test
	void unreadableToolArgumentsAreKeptOnTheCall() throws Exception {
		LlmResponse response = send("openai-compatible", i -> new Reply(200,
				"data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c\",\"function\":"
						+ "{\"name\":\"fill_box\",\"arguments\":\"{\\\"block\\\":\\\"timeout\"}}]},"
						+ "\"finish_reason\":\"tool_calls\"}]}\n\n"));

		ContentBlock.ToolCall call = (ContentBlock.ToolCall) response.blocks().getFirst();
		assertTrue(call.argumentsError().contains("timeout"));
		assertTrue(call.arguments().isEmpty());

		var anthropic = new AnthropicProvider.AnthropicStreamAccumulator(StreamListener.NONE);
		anthropic.accept("{\"type\":\"content_block_start\",\"index\":0,"
				+ "\"content_block\":{\"type\":\"tool_use\",\"id\":\"t\",\"name\":\"look\"}}");
		anthropic.accept("{\"type\":\"content_block_delta\",\"index\":0,"
				+ "\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"x\\\":\"}}");
		anthropic.accept("{\"type\":\"message_stop\"}");
		assertFalse(((ContentBlock.ToolCall) anthropic.build().blocks().getFirst()).argumentsError().isEmpty());
	}

	@Test
	void anthropicStreamReportsUsageWithCacheCounts() throws Exception {
		LlmResponse response = send("anthropic", i -> new Reply(200,
				"data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":12,"
						+ "\"cache_read_input_tokens\":3000,\"cache_creation_input_tokens\":200,\"output_tokens\":1}}}\n\n"
						+ "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
						+ "\"usage\":{\"output_tokens\":40}}\n\n"
						+ "data: {\"type\":\"message_stop\"}\n\n"));

		assertEquals(new LlmResponse.Usage(12, 40, 3000, 200), response.usage());
		assertEquals(3252, response.usage().contextTokens());
	}

	@Test
	void chatCompletionsAsksForUsageAndDoesWithoutIfRefused() throws Exception {
		String reply = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}\n\n"
				+ "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":7,"
				+ "\"prompt_tokens_details\":{\"cached_tokens\":60}}}\n\ndata: [DONE]\n\n";
		assertEquals(new LlmResponse.Usage(40, 7, 60, 0), send("openai-compatible", i -> new Reply(200, reply)).usage());
		assertTrue(requests.getFirst().getAsJsonObject("stream_options").get("include_usage").getAsBoolean());

		requests.clear();
		LlmResponse response = send("openai-compatible", i -> i == 0
				? new Reply(400, "{\"error\":{\"message\":\"Unknown parameter: 'stream_options'\"}}")
				: new Reply(200, reply));
		assertEquals("stop", response.stopReason());
		assertEquals(2, requests.size());
		assertFalse(requests.get(1).has("stream_options"));
	}

	@Test
	void anthropicCachesSystemToolsAndTheNewestMessageButNeverThinking() {
		AnthropicProvider provider = new AnthropicProvider(config("anthropic", ""));
		List<ToolRegistry.ToolSpec> tools = List.of(
				new ToolRegistry.ToolSpec("a", "a", null), new ToolRegistry.ToolSpec("b", "b", null));
		String bound = provider.prepare(new LlmRequest("sys", List.of(Message.user("build")), tools, 64), true)
				.prefixHash();
		// The newest message ends in thinking, so the marker has to step back over it.
		LlmRequest request = new LlmRequest("sys", List.of(
				Message.user("build"),
				Message.assistant(List.of(
						new ContentBlock.Text("thinking it over"),
						new ContentBlock.Thinking("plan", "sig", "", bound)))), tools, 64);

		JsonObject body = provider.buildRequestBody(request);

		assertTrue(body.getAsJsonArray("system").get(0).getAsJsonObject().has("cache_control"));
		assertFalse(body.getAsJsonArray("tools").get(0).getAsJsonObject().has("cache_control"));
		assertTrue(body.getAsJsonArray("tools").get(1).getAsJsonObject().has("cache_control"));
		var messages = body.getAsJsonArray("messages");
		assertFalse(messages.get(0).toString().contains("cache_control"));
		var newest = messages.get(1).getAsJsonObject().getAsJsonArray("content");
		assertTrue(newest.get(0).getAsJsonObject().has("cache_control"));
		assertEquals("thinking", newest.get(1).getAsJsonObject().get("type").getAsString());
		assertFalse(newest.get(1).getAsJsonObject().has("cache_control"));

		// The marker moves on with each step, and thinking bound before it moved must still match after.
		List<Message> history = new ArrayList<>(List.of(Message.user("build")));
		for (String id : List.of("c1", "c2")) {
			String hash = provider.prepare(new LlmRequest("sys", history, tools, 64), true).prefixHash();
			history.add(Message.assistant(List.of(
					new ContentBlock.Thinking("plan", "sig-" + id, "", hash),
					new ContentBlock.ToolCall(id, "a", new JsonObject()))));
			history.add(Message.toolResult(id, "a", "ok", false));
		}
		String sent = provider.buildRequestBody(new LlmRequest("sys", history, tools, 64)).toString();
		assertTrue(sent.contains("sig-c1") && sent.contains("sig-c2"));
		assertFalse(sent.matches("(?s).*\"signature\":\"sig-c\\d\",\"cache_control\".*"));
	}

	@Test
	void responsesSendsAPromptCacheKeyAndReadsCachedTokens() throws IOException {
		OpenAiResponsesProvider provider = new OpenAiResponsesProvider(config("openai", ""));
		JsonObject body = provider.buildRequestBody(
				new LlmRequest("sys", List.of(Message.user("hi")), List.of(), 64, "k".repeat(80)), true);
		assertEquals("k".repeat(64), body.get("prompt_cache_key").getAsString());

		LlmResponse response = provider.parseResponse("{\"status\":\"completed\",\"output\":[],"
				+ "\"usage\":{\"input_tokens\":100,\"output_tokens\":5,"
				+ "\"input_tokens_details\":{\"cached_tokens\":70,\"cache_write_tokens\":10}}}");
		assertEquals(new LlmResponse.Usage(20, 5, 70, 10), response.usage());
	}

	@Test
	void modelLimitsSizeTheBudgetAndAConfiguredOneWins() {
		assertEquals(200_000, ModelLimits.of("anthropic", "claude-sonnet-5-6").contextBudget(0));
		assertEquals(200_000, ModelLimits.of("openrouter", "anthropic/claude-sonnet-5.6").contextBudget(0));
		assertEquals(167_232, ModelLimits.of("anthropic", "claude-haiku-4-5-20251001").contextBudget(0));
		assertEquals(50_000, ModelLimits.of("openai", "gpt-5.4-mini").contextBudget(50_000));
		// Groq rejects a larger max_tokens than the model allows.
		assertEquals(16_384, ModelLimits.of("groq", "qwen/qwen3.8-27b").requestOutputTokens());
		assertEquals(ModelLimits.UNKNOWN, ModelLimits.of("openai", "gpt-5.4-nano"));
		assertEquals(ModelLimits.UNKNOWN, ModelLimits.of("ollama", "qwen3.8"));
		assertEquals(32_000, ModelLimits.UNKNOWN.contextBudget(0));
	}

	private void assertCutOff(String type, String body) {
		ProviderException e = assertThrows(ProviderException.class, () -> send(type, i -> new Reply(200, body)));
		assertTrue(e.isRetryable());
		assertTrue(e.userMessage().contains("cut off"), e.userMessage());
	}

	private LlmResponse send(String type, IntFunction<Reply> replies) throws Exception {
		HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			requests.add(JsonParser.parseString(
					new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject());
			Reply reply = replies.apply(requests.size() - 1);
			byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(reply.status(), bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.start();
		try {
			LlmProvider provider = ProviderFactory.create(
					config(type, "http://127.0.0.1:" + server.getAddress().getPort()));
			return provider.complete(
					new LlmRequest("sys", List.of(Message.user("hi")), List.of(), 64),
					new AtomicBoolean(),
					StreamListener.NONE);
		} finally {
			server.stop(0);
		}
	}

	private static ProviderConfig config(String type, String baseUrl) {
		return new ProviderConfig(type, baseUrl, "k", "anthropic".equals(type) ? "claude-sonnet-5-6" : "m", 5);
	}
}
