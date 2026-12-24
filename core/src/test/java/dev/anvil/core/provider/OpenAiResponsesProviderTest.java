package dev.anvil.core.provider;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.tool.ToolRegistry;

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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiResponsesProviderTest {

	private static final String DONE = "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\","
			+ "\"usage\":{\"input_tokens\":120,\"output_tokens\":30}}}";

	private final List<JsonObject> requests = Collections.synchronizedList(new ArrayList<>());
	private final Deque<Reply> replies = new ArrayDeque<>();
	private HttpServer server;

	private record Reply(int status, String body) {}

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/responses", exchange -> {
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
	void toolLoopSendsReasoningAndPhaseBack() throws Exception {
		stream(
				"{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"reasoning\"}}",
				"{\"type\":\"response.reasoning_summary_text.delta\",\"output_index\":0,\"delta\":\"Plan\"}",
				"{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"reasoning\",\"id\":\"rs_1\","
						+ "\"summary\":[{\"type\":\"summary_text\",\"text\":\"Plan\"}],\"encrypted_content\":\"ENC\"}}",
				"{\"type\":\"response.output_text.delta\",\"output_index\":1,\"delta\":\"Looking.\"}",
				"{\"type\":\"response.output_item.done\",\"output_index\":1,\"item\":{\"type\":\"message\",\"id\":\"msg_1\","
						+ "\"phase\":\"commentary\",\"content\":[{\"type\":\"output_text\",\"text\":\"Looking.\"}]}}",
				"{\"type\":\"response.output_item.added\",\"output_index\":2,\"item\":{\"type\":\"function_call\"}}",
				"{\"type\":\"response.output_item.done\",\"output_index\":2,\"item\":{\"type\":\"function_call\",\"id\":\"fc_1\","
						+ "\"call_id\":\"call_1\",\"name\":\"look\",\"arguments\":\"{\\\"x\\\":1}\"}}",
				DONE);
		OpenAiResponsesProvider provider = provider("gpt-5.4-mini");
		List<String> seen = new ArrayList<>();
		LlmResponse first = provider.complete(request(List.of(Message.user("build"))), new AtomicBoolean(), recorder(seen));

		assertEquals(List.of("think:", "think:Plan", "think:", "text:Looking.", "tool"), seen);
		assertEquals(120, first.usage().inputTokens());
		JsonObject sent = requests.getFirst();
		assertFalse(sent.get("store").getAsBoolean());
		assertEquals("{\"effort\":\"medium\",\"summary\":\"auto\"}", sent.get("reasoning").toString());
		assertEquals("sys", sent.get("instructions").getAsString());
		assertFalse(sent.getAsJsonArray("tools").get(0).getAsJsonObject().get("strict").getAsBoolean());

		ContentBlock.Image shot = new ContentBlock.Image("image/png", "AAAA");
		List<Message> history = List.of(Message.user("build"), Message.assistant(first.blocks()),
				Message.toolResult("call_1", "look", "stone", false, List.of(shot)));
		JsonArray input = provider.buildRequestBody(request(history), true).getAsJsonArray("input");

		assertEquals("{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"Plan\"}],"
				+ "\"encrypted_content\":\"ENC\"}", input.get(1).toString());
		assertEquals("{\"role\":\"assistant\",\"content\":\"Looking.\",\"phase\":\"commentary\"}", input.get(2).toString());
		assertEquals("{\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"look\",\"arguments\":\"{\\\"x\\\":1}\"}",
				input.get(3).toString());
		JsonObject output = input.get(4).getAsJsonObject();
		assertEquals("call_1", output.get("call_id").getAsString());
		assertEquals("stone", output.getAsJsonArray("output").get(0).getAsJsonObject().get("text").getAsString());
		assertEquals("data:image/png;base64,AAAA",
				output.getAsJsonArray("output").get(1).getAsJsonObject().get("image_url").getAsString());

		// Another model or provider cannot read this reasoning.
		assertEquals(4, provider("gpt-6.1-sol").buildRequestBody(request(history), true).getAsJsonArray("input").size());
		String anthropic = new AnthropicProvider(new ProviderConfig("anthropic", "", "k", "claude-sonnet-5-6", 5))
				.buildRequestBody(request(history)).toString();
		assertFalse(anthropic.contains("ENC"));
	}

	@Test
	void failuresInsideTheStreamAreClassified() {
		stream("{\"type\":\"response.failed\",\"response\":{\"status\":\"failed\",\"error\":{"
				+ "\"code\":\"rate_limit_exceeded\",\"message\":\"Please try again in 1.5s.\"}}}");
		ProviderException limited = assertThrows(ProviderException.class, this::send);
		assertTrue(limited.isRetryable());
		assertEquals(1_500L, limited.suggestedDelayMs());
		assertEquals("Rate limited by OpenAI.", limited.userMessage());

		stream("{\"type\":\"error\",\"code\":\"insufficient_quota\",\"message\":\"Check billing.\"}");
		assertEquals(ProviderException.ErrorKind.AUTH_OR_QUOTA, assertThrows(ProviderException.class, this::send).kind());

		stream("{\"type\":\"response.failed\",\"response\":{\"status\":\"failed\",\"error\":{"
				+ "\"code\":\"context_length_exceeded\",\"message\":\"Too long\"}}}");
		assertEquals(ProviderException.ErrorKind.CONTEXT_OVERFLOW,
				assertThrows(ProviderException.class, this::send).kind());

		stream("{\"type\":\"response.output_text.delta\",\"delta\":\"Hal\"}");
		IOException cutOff = assertThrows(IOException.class, this::send);
		assertTrue(ErrorClassifier.fromThrowable(cutOff, "OpenAI", "").isRetryable());
	}

	@Test
	void outputLimitIsReportedAsSuch() throws Exception {
		stream("{\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\","
				+ "\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}");
		assertEquals("length", send().stopReason());
	}

	@Test
	void refusedSummariesAreNotRequestedAgain() throws Exception {
		replies.add(new Reply(400, "{\"error\":{\"message\":"
				+ "\"Your organization must be verified to generate reasoning summaries.\"}}"));
		stream(DONE);
		stream(DONE);
		OpenAiResponsesProvider provider = provider("gpt-5.4-mini");
		LlmRequest request = request(List.of(Message.user("hi")));
		provider.complete(request, new AtomicBoolean(), StreamListener.NONE);
		provider.complete(request, new AtomicBoolean(), StreamListener.NONE);

		assertEquals(3, requests.size());
		assertFalse(requests.get(1).has("reasoning"));
		assertEquals("{\"effort\":\"medium\"}", requests.get(2).get("reasoning").toString());
	}

	@Test
	void summarizesWithoutStreaming() throws Exception {
		LlmResponse parsed = provider("gpt-4.1").parseResponse("{\"status\":\"completed\",\"output\":[{\"type\":\"message\","
				+ "\"content\":[{\"type\":\"output_text\",\"text\":\"Summary\"}]}]}");
		assertEquals(List.of(new ContentBlock.Text("Summary")), parsed.blocks());
	}

	@Test
	void onlyReasoningModelsGetReasoningSettings() {
		for (String model : List.of("gpt-5", "gpt-5.4-mini", "gpt-6.1-sol", "o4-mini")) {
			assertTrue(OpenAiResponsesProvider.supportsReasoning(model), model);
		}
		for (String model : List.of("gpt-4.1", "gpt-4o", "gpt-5-chat-latest")) {
			assertFalse(OpenAiResponsesProvider.supportsReasoning(model), model);
		}
	}

	@Test
	void onlyOpenAisOwnEndpointUsesResponses() {
		assertInstanceOf(OpenAiResponsesProvider.class, create("openai", ""));
		assertInstanceOf(OpenAiResponsesProvider.class, create("openai", "https://api.openai.com/v1/"));
		assertInstanceOf(OpenAiCompatibleProvider.class, create("openai", "http://localhost:1234/v1"));
		assertInstanceOf(OpenAiCompatibleProvider.class, create("openrouter", ""));
	}

	private static LlmProvider create(String type, String baseUrl) {
		return ProviderFactory.create(new ProviderConfig(type, baseUrl, "k", "gpt-5.4-mini", 5));
	}

	private LlmResponse send() throws Exception {
		return provider("gpt-5.4-mini")
				.complete(request(List.of(Message.user("hi"))), new AtomicBoolean(), StreamListener.NONE);
	}

	private OpenAiResponsesProvider provider(String model) {
		return new OpenAiResponsesProvider(
				new ProviderConfig("openai", "http://127.0.0.1:" + server.getAddress().getPort(), "k", model, 5));
	}

	private void stream(String... events) {
		StringBuilder body = new StringBuilder();
		for (String event : events) {
			body.append("data: ").append(event).append("\n\n");
		}
		replies.add(new Reply(200, body.toString()));
	}

	private static LlmRequest request(List<Message> messages) {
		JsonObject schema = new JsonObject();
		schema.addProperty("type", "object");
		return new LlmRequest("sys", messages, List.of(new ToolRegistry.ToolSpec("look", "Look", schema)), 512);
	}

	private static StreamListener recorder(List<String> seen) {
		return new StreamListener() {
			@Override
			public void onText(String delta) {
				seen.add("text:" + delta);
			}

			@Override
			public void onReasoning(String delta) {
				seen.add("think:" + delta);
			}

			@Override
			public void onToolCall() {
				seen.add("tool");
			}
		};
	}
}
