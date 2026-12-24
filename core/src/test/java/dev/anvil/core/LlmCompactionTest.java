package dev.anvil.core;

import com.google.gson.JsonObject;

import dev.anvil.core.agent.AgentConfig;
import dev.anvil.core.agent.AgentEvent;
import dev.anvil.core.agent.AgentLoop;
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
import dev.anvil.core.provider.ProviderException;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
class LlmCompactionTest {

	private static final int BUDGET = 800;
	private static final String SUMMARY = "- goal: stone tower at 10 64 -20";

	private final List<LlmRequest> summaryRequests = new ArrayList<>();
	private final List<LlmRequest> mainRequests = new ArrayList<>();
	private final List<AgentEvent> events = new ArrayList<>();

	@Test
	void disabledUsesHeuristicWithoutExtraProviderCall() {
		AgentLoop loop = loop(false, 60_000, request -> text(SUMMARY));
		loop.replaceHistory(longHistory());

		assertCompleted(loop);

		assertTrue(summaryRequests.isEmpty());
		assertEquals(1, mainRequests.size());
		assertEquals(AgentEvent.CompactionMethod.HEURISTIC, compaction().method());
		assertFalse(events.stream().anyMatch(AgentEvent.CompactionStarted.class::isInstance));
	}

	@Test
	void enabledButUnderBudgetDoesNotSummarize() {
		AgentLoop loop = loop(true, 60_000, request -> text(SUMMARY));
		loop.replaceHistory(List.of(Message.user("hi"), Message.assistantText("hello")));

		assertCompleted(loop);

		assertTrue(summaryRequests.isEmpty());
		assertEquals(1, mainRequests.size());
		assertFalse(events.stream().anyMatch(AgentEvent.CompactionPerformed.class::isInstance));
	}

	@Test
	void summarizesOlderMessagesAndKeepsToolPairsIntact() {
		AgentLoop loop = loop(true, 60_000, request -> text(SUMMARY));
		loop.replaceHistory(longHistory());

		assertCompleted(loop);

		assertEquals(1, summaryRequests.size());
		LlmRequest summaryRequest = summaryRequests.getFirst();
		assertTrue(summaryRequest.tools().isEmpty());
		assertEquals(1024, summaryRequest.maxTokens());
		assertEquals(1, summaryRequest.messages().size());
		assertTrue(summaryRequest.messages().getFirst().plainText().contains("called scan"));

		List<Message> sent = mainRequests.getFirst().messages();
		assertEquals("old request", sent.getFirst().plainText(), "the first request is kept verbatim");
		assertEquals(Role.USER, sent.get(1).role());
		assertTrue(sent.get(1).plainText().contains(SUMMARY));
		assertEquals("next", sent.getLast().plainText());
		assertToolPairs(sent);
		assertTrue(ContextManager.estimateTokens(sent) <= BUDGET);
		assertEquals(AgentEvent.CompactionMethod.LLM, compaction().method());
		assertEquals(sent.get(1), loop.history().get(1));
	}

	@Test
	void keepsFewerRecentMessagesAndClipsSummaryToFitBudget() {
		AgentLoop loop = loop(true, 60_000, request -> text("y".repeat(20_000)), 10_000);
		List<Message> history = new ArrayList<>();
		history.add(Message.user("old request"));
		for (int i = 0; i < 20; i++) {
			history.add(Message.user("more " + i + " " + "a".repeat(400)));
		}
		loop.replaceHistory(history);

		assertCompleted(loop);

		assertEquals(AgentEvent.CompactionMethod.LLM, compaction().method());
		assertTrue(ContextManager.estimateTokens(mainRequests.getFirst().messages()) <= BUDGET);
	}

	@Test
	void skipsSummaryWhenTheLastExchangeCannotFit() {
		AgentLoop loop = loop(true, 60_000, request -> text(SUMMARY));
		List<Message> history = new ArrayList<>(longHistory());
		history.add(Message.assistant(List.of(new ContentBlock.ToolCall("big", "scan", new JsonObject()))));
		history.add(Message.toolResult("big", "scan", "z".repeat(8_000), false));
		loop.replaceHistory(history);

		// Continue without a new prompt, so the oversized exchange is the newest one.
		assertEquals(AgentEvent.StopReason.COMPLETED, loop.continueRun(new AtomicBoolean(false), List::of).reason());

		assertTrue(summaryRequests.isEmpty());
		assertEquals(AgentEvent.CompactionMethod.HEURISTIC_FALLBACK, compaction().method());
	}

	@Test
	void fallsBackWhenSummarizationThrows() {
		assertFallback(request -> {
			throw new ProviderException(
					ProviderException.ErrorKind.TRANSIENT, 503, null, "fake", "overloaded", "", null);
		});
	}

	@Test
	void fallsBackWhenSummaryIsBlank() {
		assertFallback(request -> text("  \n "));
	}

	@Test
	void fallsBackWhenSummaryHasNoText() {
		assertFallback(request -> new LlmResponse(
				List.of(new ContentBlock.ToolCall("x", "scan", new JsonObject())), "tool_calls", LlmResponse.Usage.EMPTY));
	}

	@Test
	void fallsBackWhenProviderReturnsNull() {
		assertFallback(request -> null);
	}

	@Test
	void fallsBackOnTimeoutEvenIfProviderIgnoresCancellation() {
		CountDownLatch release = new CountDownLatch(1);
		AgentLoop loop = loop(true, 100, request -> {
			awaitIgnoringInterrupts(release);
			return text(SUMMARY);
		});
		loop.replaceHistory(longHistory());

		try {
			assertCompleted(loop);
			assertEquals(AgentEvent.CompactionMethod.HEURISTIC_FALLBACK, compaction().method());
		} finally {
			release.countDown();
		}
	}

	@Test
	void stopDuringSummarizationCancelsPromptlyAndLeavesHistoryAlone() {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AgentLoop loop = loop(true, 60_000, request -> {
			started.countDown();
			awaitIgnoringInterrupts(release);
			return text(SUMMARY);
		});
		List<Message> history = longHistory();
		loop.replaceHistory(history);
		AtomicBoolean cancelled = new AtomicBoolean(false);
		CompletableFuture<Void> stopper = CompletableFuture.runAsync(() -> {
			awaitIgnoringInterrupts(started);
			cancelled.set(true);
		});

		try {
			AgentLoop.RunResult result = loop.run("next", cancelled);

			assertEquals(AgentEvent.StopReason.CANCELLED, result.reason());
			assertEquals(0, result.steps());
			assertTrue(mainRequests.isEmpty());
			assertEquals(history.size() + 1, loop.history().size());
			assertFalse(events.stream().anyMatch(AgentEvent.CompactionPerformed.class::isInstance));
		} finally {
			release.countDown();
			stopper.join();
		}
	}

	@Test
	void overflowRecoveryUsesLlmSummary() {
		AtomicBoolean overflowed = new AtomicBoolean(false);
		AgentLoop loop = new AgentLoop(
				provider(request -> text(SUMMARY), () -> {
					if (overflowed.compareAndSet(false, true)) {
						throw new ProviderException(
								ProviderException.ErrorKind.CONTEXT_OVERFLOW, 400, null, "fake", "too long", "", null);
					}
				}),
				registry(), PermissionPolicy.allowAll(), config(true, 60_000, 100_000, 4), events::add);
		loop.replaceHistory(longHistory());

		assertCompleted(loop);

		assertEquals(1, summaryRequests.size());
		assertEquals(2, mainRequests.size());
		assertTrue(mainRequests.getLast().messages().get(1).plainText().contains(SUMMARY));
		assertToolPairs(mainRequests.getLast().messages());
	}

	@Test
	void laterFallbackCarriesEarlierLlmSummaryVerbatim() {
		String longSummary = "- detail ".repeat(30) + "END";
		AtomicBoolean fail = new AtomicBoolean(false);
		AgentLoop loop = loop(true, 60_000, request -> {
			if (fail.get()) {
				throw new IllegalStateException("boom");
			}
			return text(longSummary);
		});
		loop.replaceHistory(longHistory());
		assertCompleted(loop);
		String first = loop.history().get(1).plainText();

		fail.set(true);
		List<Message> grown = new ArrayList<>(loop.history());
		grown.addAll(longHistory());
		loop.replaceHistory(grown);
		assertCompleted(loop);

		assertEquals("old request", loop.history().getFirst().plainText());
		assertTrue(loop.history().get(1).plainText().startsWith(first));
		assertTrue(first.endsWith("END"));
		assertToolPairs(loop.history());
	}

	@Test
	void compactsBelowBudgetSoLaterStepsDoNotResummarize() {
		AgentLoop loop = multiStepLoop(request -> text(SUMMARY));

		assertCompleted(loop);

		assertEquals(21, mainRequests.size());
		// Compacting only to just under the budget would summarize far more often.
		// Fewer calls than before: keeping recent history by tokens frees more room each time.
		assertEquals(3, summaryRequests.size());
		mainRequests.forEach(r -> assertTrue(ContextManager.estimateTokens(r.messages()) <= 1_000));
	}

	@Test
	void stopsSummarizingForTheRestOfTheRunAfterAFailure() {
		AgentLoop loop = multiStepLoop(request -> {
			throw new IllegalStateException("boom");
		});

		assertCompleted(loop);

		assertEquals(1, summaryRequests.size());
		List<AgentEvent.CompactionMethod> methods = events.stream()
				.filter(AgentEvent.CompactionPerformed.class::isInstance)
				.map(e -> ((AgentEvent.CompactionPerformed) e).method())
				.toList();
		assertTrue(methods.size() > 1);
		assertEquals(AgentEvent.CompactionMethod.HEURISTIC_FALLBACK, methods.getFirst());
		assertTrue(methods.stream().skip(1).allMatch(AgentEvent.CompactionMethod.HEURISTIC::equals));

		loop.replaceHistory(List.of(
				Message.user("old request"), Message.assistantText("a".repeat(8_000)), Message.assistantText("ok")));
		assertCompleted(loop);
		assertEquals(2, summaryRequests.size(), "the next run tries again");
	}

	@Test
	void summarizesWhenLastExchangeMissesTargetButFitsBudget() {
		AgentLoop loop = loop(true, 60_000, request -> text(SUMMARY));
		List<Message> history = new ArrayList<>(longHistory());
		history.add(Message.assistant(List.of(new ContentBlock.ToolCall("big", "scan", new JsonObject()))));
		history.add(Message.toolResult("big", "scan", "z".repeat(2_000), false));
		loop.replaceHistory(history);

		assertEquals(AgentEvent.StopReason.COMPLETED, loop.continueRun(new AtomicBoolean(false), List::of).reason());

		assertEquals(AgentEvent.CompactionMethod.LLM, compaction().method());
		assertToolPairs(mainRequests.getFirst().messages());
	}

	/** Twenty tool steps of roughly 160 tokens each, against a 1,000 token budget, then a reply. */
	private AgentLoop multiStepLoop(Summarizer summarizer) {
		LlmProvider provider = new LlmProvider() {
			private int steps;

			@Override
			public String name() {
				return "fake";
			}

			@Override
			public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) throws Exception {
				if (request.tools().isEmpty()) {
					summaryRequests.add(request);
					return summarizer.summarize(request);
				}
				mainRequests.add(request);
				if (steps >= 20) {
					return text("ok");
				}
				JsonObject args = new JsonObject();
				args.addProperty("step", steps++);
				return new LlmResponse(
						List.of(new ContentBlock.ToolCall("s" + steps, "scan", args)), "tool_calls", LlmResponse.Usage.EMPTY);
			}
		};
		return new AgentLoop(
				provider,
				registry("s".repeat(600)),
				PermissionPolicy.allowAll(),
				new AgentConfig("sys", 30, 8_000, 1_000, 12, 1024, RetryPolicy.none(), 2, 3, true, 60_000),
				events::add);
	}

	private void assertFallback(Summarizer summarizer) {
		AgentLoop loop = loop(true, 60_000, summarizer);
		loop.replaceHistory(longHistory());

		assertCompleted(loop);

		assertEquals(1, summaryRequests.size());
		assertEquals(AgentEvent.CompactionMethod.HEURISTIC_FALLBACK, compaction().method());
		List<Message> sent = mainRequests.getFirst().messages();
		assertEquals("old request", sent.getFirst().plainText());
		assertTrue(sent.get(1).plainText().startsWith("[Compacted earlier conversation summary]"));
		assertToolPairs(sent);
		assertFalse(events.stream().anyMatch(AgentEvent.Error.class::isInstance));
	}

	private static void assertCompleted(AgentLoop loop) {
		assertEquals(AgentEvent.StopReason.COMPLETED, loop.run("next", new AtomicBoolean(false)).reason());
	}

	private AgentEvent.CompactionPerformed compaction() {
		return events.stream()
				.filter(AgentEvent.CompactionPerformed.class::isInstance)
				.map(AgentEvent.CompactionPerformed.class::cast)
				.findFirst()
				.orElseThrow();
	}

	private static void assertToolPairs(List<Message> messages) {
		Set<String> open = new HashSet<>();
		for (Message msg : messages) {
			msg.toolCalls().forEach(call -> open.add(call.id()));
			for (ContentBlock block : msg.blocks()) {
				if (block instanceof ContentBlock.ToolResult result) {
					assertTrue(open.remove(result.toolCallId()), "orphaned tool result " + result.toolCallId());
				}
			}
		}
		assertTrue(open.isEmpty(), "unanswered tool calls " + open);
	}

	/** Over budget, with parallel tool results straddling the default keep-recent split. */
	private static List<Message> longHistory() {
		return List.of(
				Message.user("old request"),
				Message.assistantText("Looking around. " + "a".repeat(2_400)),
				Message.assistant(List.of(
						new ContentBlock.ToolCall("c1", "scan", new JsonObject()),
						new ContentBlock.ToolCall("c2", "scan", new JsonObject()))),
				Message.toolResult("c1", "scan", "stone " + "b".repeat(800), false),
				Message.toolResult("c2", "scan", "dirt", false),
				Message.assistant(List.of(new ContentBlock.ToolCall("c3", "scan", new JsonObject()))),
				Message.toolResult("c3", "scan", "air", false),
				Message.assistantText("Done scanning.")
		);
	}

	private AgentLoop loop(boolean llm, long timeoutMs, Summarizer summarizer) {
		return loop(llm, timeoutMs, summarizer, 4);
	}

	private AgentLoop loop(boolean llm, long timeoutMs, Summarizer summarizer, int keepRecentTokens) {
		return new AgentLoop(
				provider(summarizer, () -> {}),
				registry(),
				PermissionPolicy.allowAll(),
				config(llm, timeoutMs, BUDGET, keepRecentTokens),
				events::add);
	}

	private static AgentConfig config(boolean llm, long timeoutMs, int budget, int keepRecentTokens) {
		return new AgentConfig("sys", 5, 8_000, budget, keepRecentTokens, 1024, RetryPolicy.none(), 2, 3, llm, timeoutMs);
	}

	/** Summary requests are the only ones sent without tools. */
	private LlmProvider provider(Summarizer summarizer, Runnable beforeMainReply) {
		return new LlmProvider() {
			@Override
			public String name() {
				return "fake";
			}

			@Override
			public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) throws Exception {
				if (request.tools().isEmpty()) {
					summaryRequests.add(request);
					return summarizer.summarize(request);
				}
				mainRequests.add(request);
				beforeMainReply.run();
				return text("ok");
			}
		};
	}

	private static ToolRegistry registry() {
		return registry("stone");
	}

	private static ToolRegistry registry(String output) {
		return new ToolRegistry().register(new Tool() {
			@Override
			public String name() {
				return "scan";
			}

			@Override
			public String description() {
				return "scan";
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
				return ToolResult.ok(output);
			}
		});
	}

	private static LlmResponse text(String value) {
		return new LlmResponse(List.of(new ContentBlock.Text(value)), "stop", LlmResponse.Usage.EMPTY);
	}

	private static void awaitIgnoringInterrupts(CountDownLatch latch) {
		while (true) {
			try {
				assertTrue(latch.await(5, TimeUnit.SECONDS));
				return;
			} catch (InterruptedException ignored) {
				// Simulates a provider that does not honor interruption.
			}
		}
	}

	private interface Summarizer {
		LlmResponse summarize(LlmRequest request) throws Exception;
	}
}
