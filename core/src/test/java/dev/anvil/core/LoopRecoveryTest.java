package dev.anvil.core;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import dev.anvil.core.agent.AgentConfig;
import dev.anvil.core.agent.AgentEvent;
import dev.anvil.core.agent.AgentLoop;
import dev.anvil.core.agent.AgentSession;
import dev.anvil.core.agent.ContextManager;
import dev.anvil.core.agent.RetryPolicy;
import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.provider.LlmProvider;
import dev.anvil.core.provider.LlmRequest;
import dev.anvil.core.provider.LlmResponse;
import dev.anvil.core.tool.OutputLimit;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
class LoopRecoveryTest {

	private final List<LlmRequest> requests = new ArrayList<>();
	private final List<AgentEvent> events = new ArrayList<>();
	private final List<JsonObject> executed = new ArrayList<>();
	private final Deque<LlmResponse> replies = new ArrayDeque<>();

	@Test
	void cutOffTextIsContinued() {
		replies.add(reply("length", new ContentBlock.Text("The tower is ")));
		replies.add(reply("stop", new ContentBlock.Text("done.")));

		AgentLoop loop = loop(config(10));
		AgentLoop.RunResult result = run(loop);

		assertEquals(AgentEvent.StopReason.COMPLETED, result.reason());
		assertEquals(2, requests.size());
		Message nudge = requests.get(1).messages().getLast();
		assertEquals(Role.USER, nudge.role());
		assertTrue(nudge.plainText().contains("output token limit"));
	}

	@Test
	void cutOffToolCallsNeverRun() {
		replies.add(reply("max_tokens", call("c1", "{\"count\":1}")));
		replies.add(reply("stop", new ContentBlock.Text("ok")));

		assertEquals(AgentEvent.StopReason.COMPLETED, run(loop(config(10))).reason());

		assertTrue(executed.isEmpty());
		ContentBlock.ToolResult answer = results(requests.get(1)).getFirst();
		assertTrue(answer.isError());
		assertTrue(answer.content().contains("output token limit"));
	}

	@Test
	void givesUpAfterTwoContinuations() {
		for (int i = 0; i < 3; i++) {
			replies.add(reply("MAX_TOKENS", new ContentBlock.Text("part")));
		}

		AgentLoop.RunResult result = run(loop(config(10)));

		assertEquals(AgentEvent.StopReason.ERROR, result.reason());
		assertEquals(3, requests.size());
	}

	@Test
	void emptyRepliesAreNudgedTwiceButBlockedOnesAreNot() {
		replies.add(reply("stop"));
		replies.add(reply("MALFORMED_FUNCTION_CALL"));
		replies.add(reply("stop", new ContentBlock.Text("here")));
		AgentLoop loop = loop(config(10));
		assertEquals(AgentEvent.StopReason.COMPLETED, run(loop).reason());
		assertTrue(requests.get(1).messages().getLast().plainText().contains("no visible output"));
		assertTrue(requests.get(2).messages().getLast().plainText().contains("could not be parsed"));

		requests.clear();
		replies.add(reply("content_filter"));
		assertEquals(AgentEvent.StopReason.ERROR, run(loop(config(10))).reason());
		assertEquals(1, requests.size());
	}

	@Test
	void aLostCallOrBlockedReplyIsNotMistakenForAFinishedOne() {
		replies.add(reply("MALFORMED_FUNCTION_CALL", new ContentBlock.Text("Placing it now.")));
		replies.add(reply("stop", new ContentBlock.Text("Placed.")));
		assertEquals(AgentEvent.StopReason.COMPLETED, run(loop(config(10))).reason());
		assertTrue(requests.get(1).messages().getLast().plainText().contains("could not be parsed"));

		for (int i = 0; i < 3; i++) {
			replies.add(reply("MALFORMED_FUNCTION_CALL", new ContentBlock.Text("Placing it now.")));
		}
		assertEquals(AgentEvent.StopReason.ERROR, run(loop(config(10))).reason());

		replies.add(reply("SAFETY", new ContentBlock.Text("First, ")));
		assertEquals(AgentEvent.StopReason.ERROR, run(loop(config(10))).reason());
	}

	@Test
	void unreadableArgumentsComeBackAsAToolError() {
		replies.add(reply("tool_calls", new ContentBlock.ToolCall(
				"c1", "place", new JsonObject(), "", "not a valid JSON object: {\"label\":\"timeout")));
		replies.add(reply("stop", new ContentBlock.Text("ok")));

		assertEquals(AgentEvent.StopReason.COMPLETED, run(loop(config(10))).reason());

		assertTrue(executed.isEmpty());
		ContentBlock.ToolResult answer = results(requests.get(1)).getFirst();
		assertTrue(answer.isError() && answer.content().contains("not a valid JSON object"));
		assertFalse(events.stream().anyMatch(AgentEvent.RetryScheduled.class::isInstance));
	}

	@Test
	void argumentsAreRepairedBeforeTheToolRuns() {
		replies.add(reply("tool_calls", call("c1", "{\"count\":\"3\",\"rows\":\"[\\\"ab\\\"]\",\"note\":null}")));
		replies.add(reply("tool_calls", call("c2", "{\"count\":2,\"rows\":\"cd\"}")));
		replies.add(reply("stop", new ContentBlock.Text("ok")));

		run(loop(config(10)));

		assertEquals(JsonParser.parseString("{\"count\":3,\"rows\":[\"ab\"]}"), executed.get(0));
		assertEquals(JsonParser.parseString("{\"count\":2,\"rows\":[\"cd\"]}"), executed.get(1));
	}

	@Test
	void invalidArgumentsAreExplainedWithoutRunningTheTool() {
		replies.add(reply("tool_calls", call("c1", "{\"count\":\"many\"}")));
		replies.add(reply("stop", new ContentBlock.Text("ok")));

		run(loop(config(10)));

		assertTrue(executed.isEmpty());
		String error = results(requests.get(1)).getFirst().content();
		assertTrue(error.contains("'count' must be of type integer"), error);
		assertTrue(error.contains("missing required 'rows'"), error);
	}

	@Test
	void lastStepAsksForASummaryAndRunsNoTools() {
		replies.add(reply("tool_calls", call("c1", "{\"count\":1,\"rows\":[]}")));
		replies.add(reply("tool_calls", new ContentBlock.Text("Built the walls; the roof is left."),
				call("c2", "{\"count\":2,\"rows\":[]}")));
		AgentLoop loop = loop(config(2));

		assertEquals(AgentEvent.StopReason.MAX_STEPS, run(loop).reason());

		assertEquals(1, executed.size());
		assertTrue(requests.get(1).messages().getLast().plainText().contains("last step"));
		assertFalse(loop.history().stream().anyMatch(m -> m.plainText().contains("last step")));

		// The history now ends with the model's own words, which it cannot be asked to continue.
		loop.replaceHistory(List.of(Message.user("build"), Message.assistantText("Paused.")));
		replies.add(reply("stop", new ContentBlock.Text("ok")));
		loop.continueRun(new AtomicBoolean(), List::of);
		assertEquals(Role.USER, requests.getLast().messages().getLast().role());
	}

	@Test
	void toolsKeepTheirOwnLimitAndTheirNewestOutput() {
		String output = "old\n" + "x".repeat(20_000) + "\nnewest";
		ToolRegistry registry = new ToolRegistry()
				.register(dump("chat", output, new OutputLimit(0, OutputLimit.Keep.TAIL, "Use filter.")))
				.register(dump("region", output, new OutputLimit(32_000, OutputLimit.Keep.HEAD, "")));
		replies.add(reply("tool_calls",
				new ContentBlock.ToolCall("a", "chat", new JsonObject()),
				new ContentBlock.ToolCall("b", "region", new JsonObject())));
		replies.add(reply("stop", new ContentBlock.Text("ok")));

		new AgentLoop(provider(), registry, PermissionPolicy.allowAll(), config(10), events::add)
				.run("look", new AtomicBoolean());

		List<ContentBlock.ToolResult> sent = results(requests.get(1));
		assertTrue(sent.get(0).content().endsWith("newest"));
		assertTrue(sent.get(0).content().contains("Use filter."));
		assertEquals(output, sent.get(1).content());
	}

	@Test
	void stoppingDropsQueuedFollowUpsAndReportsThem() {
		AgentSession[] session = new AgentSession[1];
		LlmProvider stopsMidRun = new LlmProvider() {
			@Override
			public String name() {
				return "fake";
			}

			@Override
			public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) {
				requests.add(request);
				if (requests.size() == 1) {
					session[0].steer("make it spruce");
					session[0].stop();
				}
				return reply("stop", new ContentBlock.Text("ok"));
			}
		};
		session[0] = new AgentSession(stopsMidRun, new ToolRegistry(), PermissionPolicy.allowAll(), config(10), events::add);

		session[0].send("build a barn");
		session[0].send("now a well");

		AgentEvent.SteersDropped dropped = events.stream()
				.filter(AgentEvent.SteersDropped.class::isInstance)
				.map(AgentEvent.SteersDropped.class::cast)
				.findFirst()
				.orElseThrow();
		assertEquals(List.of("make it spruce"), dropped.messages());
		assertFalse(session[0].history().stream().anyMatch(m -> m.plainText().equals("make it spruce")));
	}

	@Test
	void providerUsageDecidesWhenToCompact() {
		// Tiny by any estimate, but the provider says the window is nearly full.
		replies.add(new LlmResponse(
				List.of(new ContentBlock.Text("first")), "stop", new LlmResponse.Usage(100, 50, 9_000, 0)));
		replies.add(reply("stop", new ContentBlock.Text("second")));
		AgentLoop loop = loop(new AgentConfig("sys", 10, 8_000, 9_000, 1, 1024, RetryPolicy.none(), 2, 3));
		loop.replaceHistory(List.of(
				Message.user("build"), Message.assistantText("a".repeat(400)), Message.user("more"),
				Message.assistantText("b".repeat(400))));

		run(loop);
		assertFalse(events.stream().anyMatch(AgentEvent.CompactionPerformed.class::isInstance));
		assertTrue(loop.contextTokens() >= 9_150);

		run(loop);
		assertTrue(events.stream().anyMatch(AgentEvent.CompactionPerformed.class::isInstance));
		assertTrue(loop.contextTokens() < 1_000, "the old count no longer describes the history");
	}

	@Test
	void repeatedCompactionKeepsTheFirstRequestAndEarlierSummary() {
		List<Message> history = new ArrayList<>();
		history.add(Message.user("Build a lighthouse at 10 64 -20 " + "please ".repeat(40)));
		for (int i = 0; i < 6; i++) {
			history.add(Message.assistantText("step " + i + " " + "a".repeat(600)));
		}
		List<Message> once = ContextManager.forceCompact(history, 100, 0).messages();
		List<Message> grown = new ArrayList<>(once);
		grown.add(Message.user("now add a dock"));
		grown.add(Message.assistantText("b".repeat(600)));
		grown.add(Message.assistantText("done"));

		List<Message> twice = ContextManager.forceCompact(grown, 100, 0).messages();

		assertEquals(history.getFirst(), twice.getFirst());
		assertTrue(twice.get(1).plainText().contains("step 0"));
		assertTrue(twice.get(1).plainText().contains("now add a dock"));
	}

	@Test
	void oldImagesAreDroppedInBatches() {
		List<Message> history = new ArrayList<>();
		for (int images = 1; images <= 10; images++) {
			history.add(Message.toolResult(
					"c" + images, "render", "ok", false, List.of(new ContentBlock.Image("image/png", "AAAA"))));
			long kept = ContextManager.pruneImages(history, 2).stream()
					.flatMap(m -> m.blocks().stream())
					.filter(ContentBlock.Image.class::isInstance)
					.count();
			// 1..5 stay; the sixth drops four at once; nothing before the newest changes in between.
			assertEquals(images < 6 ? images : 2 + (images - 2) % 4, kept, "with " + images);
		}
	}

	@Test
	void requestsOfOneConversationShareACacheKey() {
		replies.add(reply("stop", new ContentBlock.Text("a")));
		replies.add(reply("stop", new ContentBlock.Text("b")));
		AgentLoop loop = loop(config(10));

		run(loop);
		run(loop);

		assertFalse(requests.get(0).sessionId().isEmpty());
		assertEquals(requests.get(0).sessionId(), requests.get(1).sessionId());
	}

	private AgentLoop.RunResult run(AgentLoop loop) {
		return loop.run("go", new AtomicBoolean());
	}

	private static AgentConfig config(int maxSteps) {
		return new AgentConfig("sys", maxSteps, 8_000, 100_000, 0, 1024, RetryPolicy.none(), 2, 3);
	}

	private AgentLoop loop(AgentConfig config) {
		JsonObject schema = JsonParser.parseString("""
				{"type":"object","required":["count","rows"],"properties":{
				"count":{"type":"integer"},
				"rows":{"type":"array","items":{"type":"string"}},
				"note":{"type":"string"}}}
				""").getAsJsonObject();
		ToolRegistry registry = new ToolRegistry().register(tool("place", schema, OutputLimit.DEFAULT, "placed"));
		return new AgentLoop(provider(), registry, PermissionPolicy.allowAll(), config, events::add);
	}

	private LlmProvider provider() {
		return new LlmProvider() {
			@Override
			public String name() {
				return "fake";
			}

			@Override
			public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) {
				requests.add(request);
				return replies.isEmpty() ? reply("stop", new ContentBlock.Text("ok")) : replies.poll();
			}
		};
	}

	private Tool dump(String name, String output, OutputLimit limit) {
		return tool(name, new JsonObject(), limit, output);
	}

	private Tool tool(String name, JsonObject schema, OutputLimit limit, String output) {
		return new Tool() {
			@Override
			public String name() {
				return name;
			}

			@Override
			public String description() {
				return name;
			}

			@Override
			public JsonObject parametersSchema() {
				return schema;
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public OutputLimit outputLimit() {
				return limit;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				executed.add(arguments);
				return ToolResult.ok(output);
			}
		};
	}

	private static LlmResponse reply(String stopReason, ContentBlock... blocks) {
		return new LlmResponse(List.of(blocks), stopReason, LlmResponse.Usage.EMPTY);
	}

	private static ContentBlock.ToolCall call(String id, String json) {
		return new ContentBlock.ToolCall(id, "place", JsonParser.parseString(json).getAsJsonObject());
	}

	private static List<ContentBlock.ToolResult> results(LlmRequest request) {
		return request.messages().stream()
				.flatMap(m -> m.blocks().stream())
				.filter(ContentBlock.ToolResult.class::isInstance)
				.map(ContentBlock.ToolResult.class::cast)
				.toList();
	}
}
