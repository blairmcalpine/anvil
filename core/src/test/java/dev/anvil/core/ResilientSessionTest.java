package dev.anvil.core;

import com.google.gson.JsonObject;

import dev.anvil.core.agent.AgentConfig;
import dev.anvil.core.agent.AgentEvent;
import dev.anvil.core.agent.AgentLoop;
import dev.anvil.core.agent.AgentSession;
import dev.anvil.core.agent.ContextManager;
import dev.anvil.core.agent.RetryPolicy;
import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.provider.ErrorClassifier;
import dev.anvil.core.provider.LlmProvider;
import dev.anvil.core.provider.LlmRequest;
import dev.anvil.core.provider.LlmResponse;
import dev.anvil.core.provider.ProviderException;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResilientSessionTest {

	@Test
	void retriesTransient429AndRecovers() {
		AtomicInteger calls = new AtomicInteger(0);
		LlmProvider flaky = new LlmProvider() {
			@Override
			public String name() {
				return "flaky";
			}

			@Override
			public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) {
				if (calls.incrementAndGet() <= 2) {
					throw new ProviderException(
							ProviderException.ErrorKind.TRANSIENT,
							429,
							1L,
							"flaky",
							"rate limited",
							"",
							null
					);
				}
				return new LlmResponse(List.of(new ContentBlock.Text("Recovered!")), "stop", LlmResponse.Usage.EMPTY);
			}
		};

		List<AgentEvent> events = new ArrayList<>();
		AgentConfig cfg = new AgentConfig(
				"sys",
				5,
				8_000,
				32_000,
				12,
				1024,
				new RetryPolicy(3, 1L, 2.0, 0.0, 10L, 10L),
				2,
				3
		);
		AgentSession session = new AgentSession(flaky, new ToolRegistry(), PermissionPolicy.allowAll(), cfg, events::add);
		AgentLoop.RunResult result = session.send("Hi");

		assertEquals(AgentEvent.StopReason.COMPLETED, result.reason());
		assertEquals("Recovered!", result.finalText());
		assertEquals(3, calls.get());
		assertEquals(2, events.stream().filter(AgentEvent.RetryScheduled.class::isInstance).count());
		assertEquals(AgentSession.State.IDLE, session.state());
	}

	@Test
	void resumesWithoutAppendingDuplicateUserMessage() {
		AtomicInteger calls = new AtomicInteger(0);
		List<Integer> seenMessageCounts = new ArrayList<>();
		LlmProvider provider = new LlmProvider() {
			@Override
			public String name() {
				return "resumable";
			}

			@Override
			public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) {
				seenMessageCounts.add(request.messages().size());
				if (calls.incrementAndGet() == 1) {
					throw new ProviderException(
							ProviderException.ErrorKind.BAD_REQUEST,
							400,
							null,
							"resumable",
							"temporary failure",
							"",
							null
					);
				}
				return new LlmResponse(List.of(new ContentBlock.Text("Done after resume.")), "stop", LlmResponse.Usage.EMPTY);
			}
		};

		AgentConfig cfg = new AgentConfig(
				"sys", 5, 8_000, 32_000, 12, 1024, RetryPolicy.none(), 2, 3
		);
		AgentSession session = new AgentSession(provider, new ToolRegistry(), PermissionPolicy.allowAll(), cfg, null);

		AgentLoop.RunResult first = session.send("Build a cabin");
		assertEquals(AgentEvent.StopReason.ERROR, first.reason());
		assertTrue(session.canResume());

		AgentLoop.RunResult resumed = session.resume();
		assertEquals(AgentEvent.StopReason.COMPLETED, resumed.reason());
		assertEquals("Done after resume.", resumed.finalText());
		assertEquals(List.of(1, 1), seenMessageCounts);
	}

	@Test
	void deliversSteerBeforeCompletingTurnWithNoToolCalls() {
		AtomicInteger step = new AtomicInteger(0);
		LlmProvider provider = new LlmProvider() {
			@Override
			public String name() {
				return "steer";
			}

			@Override
			public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) {
				int n = step.incrementAndGet();
				if (n == 1) {
					return new LlmResponse(List.of(new ContentBlock.Text("First answer.")), "stop", LlmResponse.Usage.EMPTY);
				}
				return new LlmResponse(List.of(new ContentBlock.Text("Saw steer!")), "stop", LlmResponse.Usage.EMPTY);
			}
		};

		AgentConfig cfg = new AgentConfig("sys", 5, 8_000, 32_000, 12, 1024, RetryPolicy.none(), 2, 3);
		AgentSession[] ref = new AgentSession[1];
		ref[0] = new AgentSession(provider, new ToolRegistry(), PermissionPolicy.allowAll(), cfg, event -> {
			if (event instanceof AgentEvent.AssistantText t && "First answer.".equals(t.text())) {
				ref[0].steer("Actually make it spruce.");
			}
		});

		AgentLoop.RunResult result = ref[0].send("Build a cabin");
		assertEquals(AgentEvent.StopReason.COMPLETED, result.reason());
		assertEquals(2, result.steps());
		assertEquals("Saw steer!", result.finalText());
	}

	@Test
	void detectsDoomLoopWithDifferentJsonKeyOrder() {
		JsonObject a = new JsonObject();
		a.addProperty("x", 1);
		a.addProperty("y", 2);
		JsonObject b = new JsonObject();
		b.addProperty("y", 2);
		b.addProperty("x", 1);

		Deque<LlmResponse> scripted = new ArrayDeque<>(List.of(
				new LlmResponse(List.of(new ContentBlock.ToolCall("c1", "fill_box", a)), "tool_calls", LlmResponse.Usage.EMPTY),
				new LlmResponse(List.of(new ContentBlock.ToolCall("c2", "fill_box", b)), "tool_calls", LlmResponse.Usage.EMPTY),
				new LlmResponse(List.of(new ContentBlock.ToolCall("c3", "fill_box", a)), "tool_calls", LlmResponse.Usage.EMPTY),
				new LlmResponse(List.of(new ContentBlock.Text("Stopped looping.")), "stop", LlmResponse.Usage.EMPTY)
		));

		LlmProvider provider = new LlmProvider() {
			@Override
			public String name() {
				return "loopy";
			}

			@Override
			public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) {
				return scripted.removeFirst();
			}
		};

		ToolRegistry tools = new ToolRegistry().register(new Tool() {
			@Override
			public String name() {
				return "fill_box";
			}

			@Override
			public String description() {
				return "fill";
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
				return ToolResult.ok("ok");
			}
		});

		List<AgentEvent> events = new ArrayList<>();
		AgentConfig cfg = new AgentConfig("sys", 10, 8_000, 32_000, 12, 1024, RetryPolicy.none(), 2, 3);
		AgentLoop loop = new AgentLoop(provider, tools, PermissionPolicy.allowAll(), cfg, events::add);
		AgentLoop.RunResult res = loop.run("go", new AtomicBoolean(false));

		assertEquals(AgentEvent.StopReason.COMPLETED, res.reason());
		assertTrue(events.stream().anyMatch(AgentEvent.DoomLoopDetected.class::isInstance));
	}

	@Test
	void prunesOldImagesWithoutMutatingHistoryAndPreservesThoughtSignature() {
		ContentBlock.Image img1 = new ContentBlock.Image("image/jpeg", "img1");
		ContentBlock.Image img2 = new ContentBlock.Image("image/jpeg", "img2");
		ContentBlock.Image img3 = new ContentBlock.Image("image/jpeg", "img3");
		ContentBlock.ToolCall call = new ContentBlock.ToolCall("c1", "capture_screenshot", new JsonObject(), "sig_xyz");

		List<Message> history = List.of(
				Message.assistant(List.of(call)),
				Message.toolResult("c1", "capture_screenshot", "s1", false, List.of(img1)),
				Message.toolResult("c2", "capture_screenshot", "s2", false, List.of(img2)),
				Message.toolResult("c3", "capture_screenshot", "s3", false, List.of(img3))
		);

		List<Message> pruned = ContextManager.pruneImages(history, 2);
		assertEquals("sig_xyz", ((ContentBlock.ToolCall) pruned.get(0).blocks().get(0)).thoughtSignature());
		assertTrue(pruned.get(1).blocks().get(1) instanceof ContentBlock.Text);
		assertTrue(pruned.get(2).blocks().get(1) instanceof ContentBlock.Image);
		assertTrue(pruned.get(3).blocks().get(1) instanceof ContentBlock.Image);
		// Original history stays intact.
		assertTrue(history.get(1).blocks().get(1) instanceof ContentBlock.Image);
		assertTrue(ContextManager.estimateTokens(pruned) < ContextManager.estimateTokens(history));
	}

	@Test
	void classifiesRetryableErrorsAndParsesGeminiRetryInfoAndRedactsKeys() {
		String geminiBody = """
				{
					"error": {
						"code": 429,
						"message": "Resource has been exhausted",
						"details": [{
							"@type": "type.googleapis.com/google.rpc.RetryInfo",
							"retryDelay": "23s"
						}]
					}
				}
				""";
		assertEquals(23_000L, ErrorClassifier.fromHttpResponse(
				new FakeResponse(429, geminiBody), "Gemini", "AIzaSecret12345"
		).suggestedDelayMs());
		assertEquals(
				ProviderException.ErrorKind.TRANSIENT,
				ErrorClassifier.fromHttpResponse(new FakeResponse(429, geminiBody), "Gemini", "").kind()
		);
		assertEquals(
				ProviderException.ErrorKind.AUTH_OR_QUOTA,
				ErrorClassifier.fromHttpResponse(new FakeResponse(429, "{\"error\":\"insufficient_quota\"}"), "OpenAI", "").kind()
		);
		assertEquals(
				ProviderException.ErrorKind.TRANSIENT,
				ErrorClassifier.fromHttpResponse(new FakeResponse(529, "overloaded"), "Anthropic", "").kind()
		);
		assertEquals(
				ProviderException.ErrorKind.CONTEXT_OVERFLOW,
				ErrorClassifier.fromHttpResponse(new FakeResponse(400, "maximum context length exceeded"), "OpenAI", "").kind()
		);

		String redacted = ProviderException.redactSecrets("bad key AIzaSecret12345 Bearer tok_987654321", "AIzaSecret12345");
		assertFalse(redacted.contains("AIzaSecret12345"));
		assertFalse(redacted.contains("tok_987654321"));
	}

	private record FakeResponse(int statusCode, String body) implements java.net.http.HttpResponse<String> {
		@Override
		public java.net.http.HttpRequest request() {
			return null;
		}

		@Override
		public java.util.Optional<java.net.http.HttpResponse<String>> previousResponse() {
			return java.util.Optional.empty();
		}

		@Override
		public java.net.http.HttpHeaders headers() {
			return java.net.http.HttpHeaders.of(java.util.Map.of(), (k, v) -> true);
		}

		@Override
		public java.util.Optional<javax.net.ssl.SSLSession> sslSession() {
			return java.util.Optional.empty();
		}

		@Override
		public java.net.URI uri() {
			return java.net.URI.create("https://example.com");
		}

		@Override
		public java.net.http.HttpClient.Version version() {
			return java.net.http.HttpClient.Version.HTTP_2;
		}
	}
}
