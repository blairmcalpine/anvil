package dev.anvil.core;

import com.google.gson.JsonObject;

import dev.anvil.core.agent.AgentConfig;
import dev.anvil.core.agent.AgentEvent;
import dev.anvil.core.agent.AgentLoop;
import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;
import dev.anvil.core.permission.PermissionDecision;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.provider.LlmProvider;
import dev.anvil.core.provider.LlmRequest;
import dev.anvil.core.provider.LlmResponse;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentLoopTest {

	@Test
	void executesToolCallAndFinishesWithFinalAnswer() {
		JsonObject args = new JsonObject();
		args.addProperty("target", "player");

		Deque<LlmResponse> scripted = new ArrayDeque<>(List.of(
				new LlmResponse(
						List.of(new ContentBlock.ToolCall("c1", "get_health", args)),
						"tool_calls",
						LlmResponse.Usage.EMPTY
				),
				new LlmResponse(
						List.of(new ContentBlock.Text("Your health is 20/20.")),
						"stop",
						LlmResponse.Usage.EMPTY
				)
		));

		ToolRegistry registry = new ToolRegistry().register(simpleTool(
				"get_health",
				PermissionKind.READ,
				(a, ctx) -> ToolResult.ok("20/20")
		));

		List<AgentEvent> events = new ArrayList<>();
		AgentLoop loop = new AgentLoop(scriptedProvider(scripted), registry, PermissionPolicy.allowAll(), AgentConfig.defaults(), events::add);
		AgentLoop.RunResult result = loop.run("How is my health?", new AtomicBoolean(false));

		assertEquals(AgentEvent.StopReason.COMPLETED, result.reason());
		assertEquals(2, result.steps());
		assertEquals("Your health is 20/20.", result.finalText());
		assertTrue(events.stream().anyMatch(AgentEvent.ToolCallEnd.class::isInstance));
	}

	@Test
	void deniesToolWhenPermissionPolicyBlocksCategory() {
		Deque<LlmResponse> scripted = new ArrayDeque<>(List.of(
				new LlmResponse(
						List.of(new ContentBlock.ToolCall("c1", "run_command", new JsonObject())),
						"tool_calls",
						LlmResponse.Usage.EMPTY
				),
				new LlmResponse(
						List.of(new ContentBlock.Text("I wasn't allowed to run that command.")),
						"stop",
						LlmResponse.Usage.EMPTY
				)
		));

		AtomicBoolean executed = new AtomicBoolean(false);
		ToolRegistry registry = new ToolRegistry().register(simpleTool(
				"run_command",
				PermissionKind.COMMAND,
				(a, ctx) -> {
					executed.set(true);
					return ToolResult.ok("ran");
				}
		));

		PermissionPolicy policy = new PermissionPolicy(
				Map.of(PermissionKind.COMMAND, PermissionDecision.DENY),
				null
		);

		AgentLoop loop = new AgentLoop(scriptedProvider(scripted), registry, policy, AgentConfig.defaults(), null);
		AgentLoop.RunResult result = loop.run("Give me diamonds", new AtomicBoolean(false));

		assertFalse(executed.get(), "Tool must not execute when permission policy denies it");
		assertEquals(AgentEvent.StopReason.COMPLETED, result.reason());
	}

	@Test
	void asksApprovalHandlerAndAllowsWhenApproved() {
		Deque<LlmResponse> scripted = new ArrayDeque<>(List.of(
				new LlmResponse(
						List.of(new ContentBlock.ToolCall("c1", "send_chat", new JsonObject())),
						"tool_calls",
						LlmResponse.Usage.EMPTY
				),
				new LlmResponse(
						List.of(new ContentBlock.Text("Sent!")),
						"stop",
						LlmResponse.Usage.EMPTY
				)
		));

		AtomicBoolean executed = new AtomicBoolean(false);
		AtomicBoolean asked = new AtomicBoolean(false);
		ToolRegistry registry = new ToolRegistry().register(simpleTool(
				"send_chat",
				PermissionKind.CHAT,
				(a, ctx) -> {
					executed.set(true);
					return ToolResult.ok("sent");
				}
		));

		PermissionPolicy policy = new PermissionPolicy(
				Map.of(PermissionKind.CHAT, PermissionDecision.ASK),
				(kind, name, args) -> {
					asked.set(true);
					return true;
				}
		);

		AgentLoop loop = new AgentLoop(scriptedProvider(scripted), registry, policy, AgentConfig.defaults(), null);
		AgentLoop.RunResult result = loop.run("Say hi", new AtomicBoolean(false));

		assertTrue(asked.get());
		assertTrue(executed.get());
		assertEquals(AgentEvent.StopReason.COMPLETED, result.reason());
	}

	@Test
	void returnsErrorResultForUnknownToolAndToolException() {
		Deque<LlmResponse> scripted = new ArrayDeque<>(List.of(
				new LlmResponse(
						List.of(
								new ContentBlock.ToolCall("c1", "nonexistent", new JsonObject()),
								new ContentBlock.ToolCall("c2", "exploding", new JsonObject())
						),
						"tool_calls",
						LlmResponse.Usage.EMPTY
				),
				new LlmResponse(
						List.of(new ContentBlock.Text("Recovered.")),
						"stop",
						LlmResponse.Usage.EMPTY
				)
		));

		ToolRegistry registry = new ToolRegistry().register(simpleTool(
				"exploding",
				PermissionKind.READ,
				(a, ctx) -> {
					throw new IllegalStateException("boom");
				}
		));

		AgentLoop loop = new AgentLoop(scriptedProvider(scripted), registry, PermissionPolicy.allowAll(), AgentConfig.defaults(), null);
		AgentLoop.RunResult result = loop.run("Trigger errors", new AtomicBoolean(false));

		assertEquals(AgentEvent.StopReason.COMPLETED, result.reason());
		List<Message> toolMessages = loop.history().stream()
				.filter(m -> m.role() == Role.TOOL)
				.toList();
		assertEquals(2, toolMessages.size());

		ContentBlock.ToolResult unknown = (ContentBlock.ToolResult) toolMessages.get(0).blocks().get(0);
		assertTrue(unknown.isError());
		assertTrue(unknown.content().contains("Unknown tool: nonexistent"));

		ContentBlock.ToolResult failed = (ContentBlock.ToolResult) toolMessages.get(1).blocks().get(0);
		assertTrue(failed.isError());
		assertTrue(failed.content().contains("boom"));
	}

	@Test
	void stopsAtMaxStepsAndTruncatesToolOutput() {
		LlmProvider infiniteToolCaller = new LlmProvider() {
			private int count = 0;

			@Override
			public String name() {
				return "infinite";
			}

			@Override
			public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) {
				count++;
				return new LlmResponse(
						List.of(new ContentBlock.ToolCall("c" + count, "noisy", new JsonObject())),
						"tool_calls",
						LlmResponse.Usage.EMPTY
				);
			}
		};

		ToolRegistry registry = new ToolRegistry().register(simpleTool(
				"noisy",
				PermissionKind.READ,
				(a, ctx) -> ToolResult.ok("z".repeat(500))
		));

		AgentConfig cfg = new AgentConfig("sys", 2, 50, 10_000, 12);
		AgentLoop loop = new AgentLoop(infiniteToolCaller, registry, PermissionPolicy.allowAll(), cfg, null);
		AgentLoop.RunResult result = loop.run("loop forever", new AtomicBoolean(false));

		assertEquals(AgentEvent.StopReason.MAX_STEPS, result.reason());
		assertEquals(2, result.steps());

		ContentBlock.ToolResult tr = loop.history().stream()
				.filter(m -> m.role() == Role.TOOL)
				.map(m -> (ContentBlock.ToolResult) m.blocks().get(0))
				.findFirst()
				.orElseThrow();
		assertTrue(tr.content().contains("omitted 450 characters"));
	}

	@Test
	void respectsCancellationBeforeFirstStep() {
		LlmProvider failIfCalled = new LlmProvider() {
			@Override
			public String name() {
				return "fail";
			}

			@Override
			public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) {
				throw new AssertionError("Should not call provider when cancelled");
			}
		};

		AgentLoop loop = new AgentLoop(
				failIfCalled,
				new ToolRegistry(),
				PermissionPolicy.allowAll(),
				AgentConfig.defaults(),
				null
		);
		AgentLoop.RunResult result = loop.run("hello", new AtomicBoolean(true));
		assertEquals(AgentEvent.StopReason.CANCELLED, result.reason());
		assertEquals(0, result.steps());
	}

	@Test
	void emptyResponseEmitsErrorWithFinishReasonAndStopsWithError() {
		LlmResponse cutOff = new LlmResponse(List.of(), "MAX_TOKENS", new LlmResponse.Usage(120, 4096));
		// Two continuations are tried before giving up.
		Deque<LlmResponse> scripted = new ArrayDeque<>(List.of(cutOff, cutOff, cutOff));

		List<AgentEvent> events = new ArrayList<>();
		AgentLoop loop = new AgentLoop(
				scriptedProvider(scripted),
				new ToolRegistry(),
				PermissionPolicy.allowAll(),
				AgentConfig.defaults(),
				events::add
		);
		AgentLoop.RunResult result = loop.run("hello", new AtomicBoolean(false));

		assertEquals(AgentEvent.StopReason.ERROR, result.reason());
		assertEquals(3, result.steps());
		AgentEvent.Error error = events.stream()
				.filter(AgentEvent.Error.class::isInstance)
				.map(AgentEvent.Error.class::cast)
				.findFirst()
				.orElseThrow();
		assertEquals("The model ran out of output tokens before replying.", error.message());
		assertEquals("finishReason=MAX_TOKENS, in=120, out=4096", error.detail());
		assertTrue(loop.history().stream().noneMatch(m -> m.role() == Role.ASSISTANT));
	}

	private static LlmProvider scriptedProvider(Deque<LlmResponse> scripted) {
		return new LlmProvider() {
			@Override
			public String name() {
				return "mock";
			}

			@Override
			public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) {
				return scripted.removeFirst();
			}
		};
	}

	private static Tool simpleTool(String name, PermissionKind kind, ToolExecutor executor) {
		return new Tool() {
			@Override
			public String name() {
				return name;
			}

			@Override
			public String description() {
				return "Test tool " + name;
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject schema = new JsonObject();
				schema.addProperty("type", "object");
				return schema;
			}

			@Override
			public PermissionKind permissionKind() {
				return kind;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				return executor.run(arguments, context);
			}
		};
	}

	@FunctionalInterface
	private interface ToolExecutor {
		ToolResult run(JsonObject arguments, ToolContext context);
	}
}
