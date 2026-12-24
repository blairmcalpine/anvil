package dev.anvil.core.provider;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import dev.anvil.core.agent.ContextManager;
import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Anthropic rejects thinking whose earlier conversation changed, and Anvil rewrites history on purpose. */
class ThinkingReplayTest {

	private static final ContentBlock.Image IMAGE = new ContentBlock.Image("image/png", "AAAA");
	private final AnthropicProvider provider = provider("");

	@Test
	void sendsThinkingBackFirstDuringAToolLoop() {
		List<Message> history = new ArrayList<>(List.of(Message.user("build")));
		step(history, "c1", List.of());
		step(history, "c2", List.of());

		assertEquals(List.of("sig-c1", "sig-c2"), sentSignatures(history));
		JsonObject first = body(history).getAsJsonArray("messages").get(1).getAsJsonObject()
				.getAsJsonArray("content").get(0).getAsJsonObject();
		assertEquals("thinking", first.get("type").getAsString());
		assertEquals("plan", first.get("thinking").getAsString());
	}

	@Test
	void pruningAnImageDropsOnlyThinkingThatSawIt() {
		List<Message> history = new ArrayList<>(List.of(Message.user("build")));
		step(history, "c1", List.of(IMAGE));
		step(history, "c2", List.of(IMAGE));
		// c1 came before the first image. c2 saw it, and it is about to be pruned.
		List<Message> pruned = ContextManager.pruneImages(history, 0);
		assertEquals(List.of("sig-c1"), sentSignatures(pruned));

		// Reasoning produced from the pruned history stays usable while that history holds.
		step(pruned = new ArrayList<>(pruned), "c3", List.of());
		assertEquals(List.of("sig-c1", "sig-c3"), sentSignatures(pruned));
	}

	@Test
	void changedInstructionsAndFinishedTurnsSendNoThinking() {
		List<Message> history = new ArrayList<>(List.of(Message.user("build")));
		step(history, "c1", List.of());
		assertEquals(List.of(), signatures(provider.buildRequestBody(new LlmRequest("other", history, List.of(), 64))));

		history.add(Message.user("make it spruce"));
		assertEquals(List.of("sig-c1"), sentSignatures(history), "a steer continues the turn");
		history.add(Message.user("and add a door"));
		assertEquals(List.of("sig-c1"), sentSignatures(history), "so do several");

		history.add(Message.assistant(List.of(new ContentBlock.Text("done"))));
		history.add(Message.user("now a barn"));
		assertEquals(List.of(), sentSignatures(history));
	}

	@Test
	void asksForReasoningOnlyWhereTheModelAcceptsIt() {
		for (String model : List.of("claude-sonnet-5-6", "claude-opus-5", "claude-opus-4-6", "claude-fable-5-2")) {
			assertTrue(AnthropicProvider.supportsAdaptiveThinking(model), model);
		}
		for (String model : List.of(
				"claude-haiku-4-5-20251001", "claude-opus-4-20250514", "claude-3-7-sonnet-latest", "custom")) {
			assertFalse(AnthropicProvider.supportsAdaptiveThinking(model), model);
		}
		for (String model : List.of("gemini-2.5-flash", "gemini-3.8-flash", "gemini-4-neon", "models/gemini-helium")) {
			assertTrue(GeminiProvider.supportsThoughts(model), model);
		}
		for (String model : List.of("gemini-2.0-flash", "gemini-1.5-pro", "gemma-3")) {
			assertFalse(GeminiProvider.supportsThoughts(model), model);
		}
	}

	@Test
	void rejectedThinkingIsResentWithoutIt() throws Exception {
		List<JsonObject> requests = Collections.synchronizedList(new ArrayList<>());
		HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			requests.add(JsonParser.parseString(
					new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject());
			boolean rejected = requests.size() == 1;
			byte[] reply = (rejected
					? "{\"error\":{\"message\":\"messages.1.content.0: The block is bound to a different conversation\"}}"
					: "data: {\"type\":\"content_block_start\",\"index\":0,"
							+ "\"content_block\":{\"type\":\"text\",\"text\":\"ok\"}}\n\n"
							+ "data: {\"type\":\"message_stop\"}\n\n")
					.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(rejected ? 400 : 200, reply.length);
			exchange.getResponseBody().write(reply);
			exchange.close();
		});
		server.start();
		try {
			List<Message> history = new ArrayList<>(List.of(Message.user("build")));
			step(history, "c1", List.of());
			LlmResponse response = provider("http://127.0.0.1:" + server.getAddress().getPort())
					.complete(request(history), new AtomicBoolean(), StreamListener.NONE);

			assertEquals(List.of(new ContentBlock.Text("ok")), response.blocks());
			assertEquals(2, requests.size());
			assertEquals("summarized", requests.get(0).getAsJsonObject("thinking").get("display").getAsString());
			assertEquals(List.of("sig-c1"), signatures(requests.get(0)));
			assertFalse(requests.get(1).has("thinking"));
			assertEquals(List.of(), signatures(requests.get(1)));
		} finally {
			server.stop(0);
		}
	}

	/** Appends a model reply that thought about {@code history} as it is now, then its tool result. */
	private void step(List<Message> history, String callId, List<ContentBlock.Image> images) {
		String hash = provider.prepare(request(history), true).prefixHash();
		history.add(Message.assistant(List.of(
				new ContentBlock.Thinking("plan", "sig-" + callId, "", hash),
				new ContentBlock.ToolCall(callId, "look", new JsonObject()))));
		history.add(Message.toolResult(callId, "look", "ok", false, images));
	}

	private List<String> sentSignatures(List<Message> history) {
		return signatures(body(history));
	}

	private JsonObject body(List<Message> history) {
		return provider.buildRequestBody(request(history));
	}

	private static List<String> signatures(JsonObject body) {
		List<String> found = new ArrayList<>();
		JsonArray messages = body.getAsJsonArray("messages");
		messages.forEach(m -> m.getAsJsonObject().getAsJsonArray("content").forEach(b -> {
			if (b.getAsJsonObject().has("signature")) {
				found.add(b.getAsJsonObject().get("signature").getAsString());
			}
		}));
		return found;
	}

	private static LlmRequest request(List<Message> history) {
		return new LlmRequest("sys", List.copyOf(history), List.of(), 64);
	}

	private static AnthropicProvider provider(String baseUrl) {
		return new AnthropicProvider(new ProviderConfig("anthropic", baseUrl, "k", "claude-sonnet-5-6", 5));
	}
}
