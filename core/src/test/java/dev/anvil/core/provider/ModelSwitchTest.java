package dev.anvil.core.provider;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import dev.anvil.core.agent.AgentConfig;
import dev.anvil.core.agent.AgentSession;
import dev.anvil.core.agent.AgentSetup;
import dev.anvil.core.message.Role;
import dev.anvil.core.permission.PermissionDecision;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;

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
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelSwitchTest {

	/** A thinking block, then a call of the {@code look} tool. */
	private static final String CLAUDE_CALLS = sse(
			"{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\"}}",
			"{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\","
					+ "\"signature\":\"from-the-first-model\"}}",
			"{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_1\","
					+ "\"name\":\"look\",\"input\":{}}}",
			"{\"type\":\"message_stop\"}");
	private static final String CLAUDE_DONE = sse(
			"{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"done\"}}",
			"{\"type\":\"message_stop\"}");
	private static final String CHAT_DONE =
			sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");

	private final List<JsonObject> requests = Collections.synchronizedList(new ArrayList<>());
	private final Deque<String> replies = new ArrayDeque<>();
	private final AtomicReference<AgentSetup> setup = new AtomicReference<>();
	private HttpServer server;

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			requests.add(JsonParser.parseString(
					new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject());
			byte[] body = replies.removeFirst().getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(200, body.length);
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
	void aSwitchDuringARunTakesTheHistoryButNotTheReasoningToTheNewModel() {
		AgentSetup first = setup("anthropic", "claude-opus-5-6", 1_000);
		AgentSetup second = setup("anthropic", "claude-sonnet-5-6", 2_000);
		setup.set(first);
		// The player switches while the tool is running.
		AgentSession session = session(() -> setup.set(second));
		replies.add(CLAUDE_CALLS);
		replies.add(CLAUDE_DONE);

		session.send("build");

		assertEquals("claude-opus-5-6", requests.get(0).get("model").getAsString());
		assertEquals(1_000, requests.get(0).get("max_tokens").getAsInt());
		assertEquals("claude-sonnet-5-6", requests.get(1).get("model").getAsString());
		assertEquals(2_000, requests.get(1).get("max_tokens").getAsInt());
		String sent = requests.get(1).toString();
		assertTrue(sent.contains("tool_use") && sent.contains("tool_result"), sent);
		assertFalse(sent.contains("from-the-first-model"), sent);
	}

	@Test
	void theSameModelStillGetsItsReasoningBack() {
		setup.set(setup("anthropic", "claude-opus-5-6", 1_000));
		AgentSession session = session(() -> {
		});
		replies.add(CLAUDE_CALLS);
		replies.add(CLAUDE_DONE);

		session.send("build");

		assertTrue(requests.get(1).toString().contains("from-the-first-model"));
	}

	@Test
	void anotherProviderPicksUpTheConversationAtTheNextMessage() {
		setup.set(setup("anthropic", "claude-opus-5-6", 1_000));
		AgentSession session = session(() -> {
		});
		replies.add(CLAUDE_CALLS);
		replies.add(CLAUDE_DONE);
		session.send("build");

		setup.set(setup("openai-compatible", "other", 1_000));
		replies.add(CHAT_DONE);
		session.send("and a roof");

		JsonObject last = requests.getLast();
		assertEquals("other", last.get("model").getAsString());
		String sent = last.toString();
		assertTrue(sent.contains("build") && sent.contains("call_1") && sent.contains("and a roof"), sent);
		assertFalse(sent.contains("from-the-first-model"), sent);
		assertEquals(Role.USER, session.history().getFirst().role());
		assertEquals(6, session.history().size());
	}

	private AgentSetup setup(String type, String model, int maxOutput) {
		String url = "http://127.0.0.1:" + server.getAddress().getPort();
		return new AgentSetup(
				ProviderFactory.create(new ProviderConfig(type, url, "k", model, 0)),
				new AgentConfig("sys", 5, 1_000, 100_000, 0, maxOutput));
	}

	private AgentSession session(Runnable onLook) {
		ToolRegistry tools = new ToolRegistry();
		tools.register(new Tool() {
			@Override
			public String name() {
				return "look";
			}

			@Override
			public String description() {
				return "Looks around.";
			}

			@Override
			public JsonObject parametersSchema() {
				return new JsonObject();
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				onLook.run();
				return ToolResult.ok("stone");
			}
		});
		PermissionPolicy permissions = new PermissionPolicy(
				Map.of(PermissionKind.READ, PermissionDecision.ALLOW), (kind, name, arguments) -> true);
		return new AgentSession(setup::get, tools, permissions, event -> {
		});
	}

	private static String sse(String... events) {
		StringBuilder body = new StringBuilder();
		for (String event : events) {
			body.append("data: ").append(event).append("\n\n");
		}
		return body.toString();
	}
}
