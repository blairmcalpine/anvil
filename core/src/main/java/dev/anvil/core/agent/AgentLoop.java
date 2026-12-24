package dev.anvil.core.agent;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.provider.ErrorClassifier;
import dev.anvil.core.provider.LlmProvider;
import dev.anvil.core.provider.LlmRequest;
import dev.anvil.core.provider.LlmResponse;
import dev.anvil.core.provider.ProviderException;
import dev.anvil.core.provider.StreamListener;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Minimal, explicit agent loop modeled after pi-mono and opencode:
 *
 * <pre>
 *   while not done:
 *     1. compact history if over budget + prune old outbound images
 *     2. call LLM provider with bounded retry on transient errors (429/5xx/529)
 *        and single compact-and-retry on context overflow
 *     3. emit assistant text and append message
 *     4. if no tool calls -&gt; drain any queued steer messages, else done
 *     5. for each tool call: doom-loop check -&gt; permission -&gt; execute -&gt; truncate -&gt; append result
 *     6. drain any queued steer messages before next step
 * </pre>
 */
public final class AgentLoop {

	private static final Set<String> POLLING_TOOLS = Set.of("get_recent_chat");

	private final LlmProvider provider;
	private final ToolRegistry tools;
	private final PermissionPolicy permissions;
	private final AgentConfig config;
	private final Consumer<AgentEvent> listener;
	private final LlmCompactor compactor;
	private final Object historyLock = new Object();
	private final List<Message> history = new ArrayList<>();
	private final Deque<String> recentCallSignatures = new ArrayDeque<>();
	/** Set by a failed summary call, so a slow or broken provider costs at most one timeout per run. */
	private boolean summaryFailed;

	public AgentLoop(
			LlmProvider provider,
			ToolRegistry tools,
			PermissionPolicy permissions,
			AgentConfig config,
			Consumer<AgentEvent> listener
	) {
		this.provider = Objects.requireNonNull(provider, "provider must not be null");
		this.tools = Objects.requireNonNull(tools, "tools must not be null");
		this.permissions = Objects.requireNonNull(permissions, "permissions must not be null");
		this.config = Objects.requireNonNull(config, "config must not be null");
		this.listener = listener != null ? listener : e -> {};
		this.compactor = new LlmCompactor(provider, config);
	}

	public List<Message> history() {
		synchronized (historyLock) {
			return List.copyOf(history);
		}
	}

	public void clearHistory() {
		synchronized (historyLock) {
			history.clear();
			recentCallSignatures.clear();
		}
	}

	public void replaceHistory(List<Message> messages) {
		Objects.requireNonNull(messages, "messages must not be null");
		synchronized (historyLock) {
			history.clear();
			history.addAll(messages);
			recentCallSignatures.clear();
		}
	}

	public RunResult run(String userPrompt, AtomicBoolean cancelled) {
		return run(userPrompt, cancelled, List::of);
	}

	public RunResult run(String userPrompt, AtomicBoolean cancelled, Supplier<List<String>> steerSupplier) {
		Objects.requireNonNull(userPrompt, "userPrompt must not be null");
		if (userPrompt.isBlank()) {
			throw new IllegalArgumentException("userPrompt must not be blank");
		}
		synchronized (historyLock) {
			recentCallSignatures.clear();
			history.add(Message.user(userPrompt));
		}
		return continueRun(cancelled, steerSupplier);
	}

	/**
	 * Continues executing from the current durable history without appending a new user message.
	 * Used for {@code resume()} after transient errors, cancellations, or {@code MAX_STEPS}.
	 */
	public RunResult continueRun(AtomicBoolean cancelled, Supplier<List<String>> steerSupplier) {
		AtomicBoolean abort = cancelled != null ? cancelled : new AtomicBoolean(false);
		Supplier<List<String>> drainSteers = steerSupplier != null ? steerSupplier : List::of;

		int steps = 0;
		String lastText = "";
		boolean overflowRecoveryAttempted = false;
		summaryFailed = false;

		while (steps < config.maxSteps()) {
			if (abort.get()) {
				return finish(steps, lastText, AgentEvent.StopReason.CANCELLED);
			}

			List<Message> requestMessages = compactPruneAndSnapshot(abort);
			if (abort.get()) {
				return finish(steps, lastText, AgentEvent.StopReason.CANCELLED);
			}
			steps++;
			emit(new AgentEvent.TurnStart(steps, requestMessages.size()));

			ProviderCallResult callResult = callWithRetry(requestMessages, abort, overflowRecoveryAttempted);
			if (callResult.overflowCompacted) {
				overflowRecoveryAttempted = true;
			}
			if (callResult.stopReason != null) {
				return finish(steps, lastText, callResult.stopReason);
			}

			LlmResponse response = callResult.response;
			Message assistantMsg = Message.assistant(response.blocks());
			String text = assistantMsg.plainText();
			List<ContentBlock.ToolCall> toolCalls = assistantMsg.toolCalls();

			// Do not persist completely empty assistant messages (e.g. SAFETY / content_filter blocks),
			// as sending empty content/parts back fails with 400 on Anthropic and Gemini.
			if (text.isEmpty() && toolCalls.isEmpty()) {
				emit(new AgentEvent.Error(
						emptyResponseMessage(response.stopReason()),
						"finishReason=" + response.stopReason()
								+ ", in=" + response.usage().inputTokens()
								+ ", out=" + response.usage().outputTokens()
				));
				return finish(steps, lastText, AgentEvent.StopReason.ERROR);
			}

			appendHistory(assistantMsg);

			if (!text.isEmpty()) {
				lastText = text;
				if (!callResult.streamedText) {
					emit(new AgentEvent.AssistantText(text));
				}
			}

			if (toolCalls.isEmpty()) {
				if (appendSteers(drainSteers)) {
					continue;
				}
				return finish(steps, lastText, AgentEvent.StopReason.COMPLETED);
			}

			for (int i = 0; i < toolCalls.size(); i++) {
				if (abort.get()) {
					// Close out remaining unexecuted tool calls so the next turn stays protocol-valid
					// on OpenAI, Anthropic, and Gemini (no orphaned tool_use/tool_calls/functionCall).
					for (int j = i; j < toolCalls.size(); j++) {
						ContentBlock.ToolCall skipped = toolCalls.get(j);
						appendHistory(Message.toolResult(skipped.id(), skipped.name(), "Cancelled before execution.", true));
					}
					return finish(steps, lastText, AgentEvent.StopReason.CANCELLED);
				}
				executeToolCall(toolCalls.get(i), abort);
			}

			appendSteers(drainSteers);
		}

		return finish(steps, lastText, AgentEvent.StopReason.MAX_STEPS);
	}

	private ProviderCallResult callWithRetry(
			List<Message> initialMessages,
			AtomicBoolean abort,
			boolean overflowRecoveryAlreadyAttempted
	) {
		List<Message> currentMessages = initialMessages;
		boolean overflowCompacted = false;
		RetryPolicy policy = config.retryPolicy();
		int attempt = 0;

		while (true) {
			if (abort.get()) {
				return ProviderCallResult.stopped(AgentEvent.StopReason.CANCELLED, overflowCompacted);
			}

			LlmRequest request = new LlmRequest(
					config.systemPrompt(),
					currentMessages,
					tools.specs(),
					config.maxOutputTokens()
			);

			StreamRelay relay = new StreamRelay();
			try {
				LlmResponse response = provider.complete(request, abort, relay);
				relay.endReasoning();
				if (response == null) {
					emit(new AgentEvent.Error("Provider returned null response."));
					return ProviderCallResult.stopped(AgentEvent.StopReason.ERROR, overflowCompacted);
				}
				return ProviderCallResult.ok(response, overflowCompacted, relay.streamedText);
			} catch (Exception e) {
				relay.endReasoning();
				if (abort.get()) {
					return ProviderCallResult.stopped(AgentEvent.StopReason.CANCELLED, overflowCompacted);
				}
				if (e instanceof InterruptedException) {
					Thread.currentThread().interrupt();
					return ProviderCallResult.stopped(AgentEvent.StopReason.CANCELLED, overflowCompacted);
				}

				ProviderException classified = ErrorClassifier.fromThrowable(e, provider.name(), "");
				if (classified.kind() == ProviderException.ErrorKind.CANCELLED) {
					return ProviderCallResult.stopped(AgentEvent.StopReason.CANCELLED, overflowCompacted);
				}

				if (classified.kind() == ProviderException.ErrorKind.CONTEXT_OVERFLOW
						&& !overflowRecoveryAlreadyAttempted
						&& !overflowCompacted) {
					List<Message> compacted = forceCompactAndSnapshot(abort);
					if (abort.get()) {
						return ProviderCallResult.stopped(AgentEvent.StopReason.CANCELLED, overflowCompacted);
					}
					if (compacted != null) {
						overflowCompacted = true;
						currentMessages = ContextManager.pruneImages(compacted, config.maxRetainedImages());
						continue;
					}
				}

				if (classified.isRetryable() && attempt < policy.maxAttempts()) {
					attempt++;
					long delayMs = policy.delayMs(
							attempt,
							classified.suggestedDelayMs(),
							ThreadLocalRandom.current().nextDouble()
					);
					emit(new AgentEvent.RetryScheduled(attempt, policy.maxAttempts(), delayMs, classified.userMessage()));
					boolean waited = RetryPolicy.sleepInterruptibly(delayMs, abort);
					if (!waited) {
						return ProviderCallResult.stopped(AgentEvent.StopReason.CANCELLED, overflowCompacted);
					}
					continue;
				}

				String message = classified.userMessage();
				if (classified.isRetryable() && attempt > 0) {
					message += " Gave up after " + attempt + (attempt == 1 ? " retry." : " retries.");
				}
				emit(new AgentEvent.Error(message, classified.getMessage()));
				return ProviderCallResult.stopped(AgentEvent.StopReason.ERROR, overflowCompacted);
			}
		}
	}

	private boolean appendSteers(Supplier<List<String>> steerSupplier) {
		List<String> steers = steerSupplier.get();
		if (steers == null || steers.isEmpty()) {
			return false;
		}
		boolean added = false;
		for (String msg : steers) {
			if (msg != null && !msg.isBlank()) {
				appendHistory(Message.user(msg));
				emit(new AgentEvent.SteerDelivered(msg));
				added = true;
			}
		}
		return added;
	}

	private List<Message> compactPruneAndSnapshot(AtomicBoolean abort) {
		List<Message> source = history();
		// Prune old images before estimating tokens so omitted images don't trigger needless compaction.
		List<Message> pruned = ContextManager.pruneImages(source, config.maxRetainedImages());
		int tokens = ContextManager.estimateTokens(pruned);
		if (tokens > config.contextTokenBudget() && pruned.size() > config.keepRecentMessages()) {
			compact(source, pruned, config.keepRecentMessages(), tokens, abort);
		}
		return ContextManager.pruneImages(history(), config.maxRetainedImages());
	}

	private List<Message> forceCompactAndSnapshot(AtomicBoolean abort) {
		List<Message> source = history();
		int keep = Math.max(2, config.keepRecentMessages() / 2);
		boolean compacted = compact(source, source, keep, ContextManager.estimateTokens(source), abort);
		return compacted ? history() : null;
	}

	/**
	 * Replaces the durable history {@code source} with a compacted form of {@code input}. The
	 * summarization call runs outside the history lock so readers are never blocked on the network.
	 */
	private boolean compact(
			List<Message> source,
			List<Message> input,
			int keepRecent,
			int tokensBefore,
			AtomicBoolean abort
	) {
		List<Message> replacement = null;
		AgentEvent.CompactionMethod method = AgentEvent.CompactionMethod.HEURISTIC;
		if (config.llmCompaction() && !summaryFailed) {
			boolean[] called = {false};
			replacement = compactor.compact(input, keepRecent, abort, () -> {
				called[0] = true;
				emit(new AgentEvent.CompactionStarted(tokensBefore));
			});
			if (abort.get()) {
				return false;
			}
			summaryFailed = called[0] && replacement == null;
			method = replacement != null
					? AgentEvent.CompactionMethod.LLM
					: AgentEvent.CompactionMethod.HEURISTIC_FALLBACK;
		}
		if (replacement == null) {
			ContextManager.CompactionResult result = ContextManager.forceCompact(input, keepRecent, tokensBefore);
			if (!result.compacted()) {
				return false;
			}
			replacement = result.messages();
		}
		synchronized (historyLock) {
			if (!history.equals(source)) {
				return false;
			}
			history.clear();
			history.addAll(replacement);
		}
		emit(new AgentEvent.CompactionPerformed(source.size(), replacement.size(), tokensBefore, method));
		return true;
	}

	private void appendHistory(Message message) {
		synchronized (historyLock) {
			history.add(message);
		}
	}

	private boolean isDoomLoop(ContentBlock.ToolCall call) {
		int threshold = config.doomLoopThreshold();
		if (threshold <= 1 || POLLING_TOOLS.contains(call.name())) {
			return false;
		}
		String sig = call.name() + ":" + ContextManager.canonicalJson(call.arguments());
		synchronized (historyLock) {
			recentCallSignatures.addLast(sig);
			while (recentCallSignatures.size() > threshold) {
				recentCallSignatures.removeFirst();
			}
			if (recentCallSignatures.size() < threshold) {
				return false;
			}
			for (String prev : recentCallSignatures) {
				if (!prev.equals(sig)) {
					return false;
				}
			}
			return true;
		}
	}

	private void executeToolCall(ContentBlock.ToolCall call, AtomicBoolean abort) {
		emit(new AgentEvent.ToolCallStart(call.id(), call.name(), call.arguments()));
		long start = System.currentTimeMillis();

		ToolResult result;
		try {
			if (isDoomLoop(call)) {
				emit(new AgentEvent.DoomLoopDetected(call.name(), config.doomLoopThreshold()));
				result = ToolResult.error(
						"Repeated identical tool call '" + call.name() + "' " + config.doomLoopThreshold()
								+ " times in a row. Stop repeating it and try a different approach or explain the blocker."
				);
			} else {
				Optional<Tool> maybeTool = tools.get(call.name());
				if (maybeTool.isEmpty()) {
					result = ToolResult.error("Unknown tool: " + call.name());
				} else {
					Tool tool = maybeTool.get();
					boolean allowed = permissions.isPermitted(tool.permissionKind(), tool.name(), call.arguments());
					emit(new AgentEvent.PermissionChecked(tool.name(), tool.permissionKind(), allowed));

					if (!allowed) {
						result = ToolResult.error("Permission denied for tool '" + tool.name()
								+ "' (category: " + tool.permissionKind() + ").");
					} else {
						ToolContext ctx = new ToolContext(
								abort, msg -> emit(new AgentEvent.ToolProgress(call.id(), call.name(), msg)));
						result = tool.execute(call.arguments(), ctx);
						if (result == null) {
							result = ToolResult.ok("");
						}
					}
				}
			}
		} catch (Exception e) {
			String err = e.getMessage() != null && !e.getMessage().isBlank()
					? e.getMessage()
					: e.getClass().getSimpleName();
			result = ToolResult.error("Tool failed: " + err);
		}

		result = result.truncateTo(config.maxToolOutputChars());
		long elapsed = System.currentTimeMillis() - start;

		appendHistory(Message.toolResult(call.id(), call.name(), result.text(), result.isError(), result.images()));
		emit(new AgentEvent.ToolCallEnd(call.id(), call.name(), result, elapsed));
	}

	private static String emptyResponseMessage(String stopReason) {
		String reason = stopReason == null ? "" : stopReason.toLowerCase(Locale.ROOT);
		if (reason.contains("max_tokens") || reason.contains("length")) {
			return "The model ran out of output tokens before replying.";
		}
		if (reason.contains("safety") || reason.contains("filter") || reason.contains("refusal")
				|| reason.contains("recitation") || reason.contains("blocked")) {
			return "The provider's safety filter blocked the reply.";
		}
		return "The model returned an empty response.";
	}

	private RunResult finish(int steps, String finalText, AgentEvent.StopReason reason) {
		emit(new AgentEvent.TurnEnd(steps, finalText, reason));
		return new RunResult(steps, finalText, reason);
	}

	private void emit(AgentEvent event) {
		listener.accept(event);
	}

	/** Turns one streamed reply into events and measures how long the model reasoned. */
	private final class StreamRelay implements StreamListener {
		/** The first stretch counts from the request, since models often reason before sending anything. */
		private long reasoningStartNs = System.nanoTime();
		private long lastReasoningNs;
		private boolean reasoning;
		private boolean streamedText;

		@Override
		public void onText(String delta) {
			if (delta != null && !delta.isEmpty()) {
				endReasoning();
				streamedText = true;
				emit(new AgentEvent.TextDelta(delta));
			}
		}

		@Override
		public void onReasoning(String delta) {
			lastReasoningNs = System.nanoTime();
			if (!reasoning) {
				reasoning = true;
				if (reasoningStartNs == 0) {
					reasoningStartNs = lastReasoningNs;
				}
			}
			if (delta != null && !delta.isEmpty()) {
				emit(new AgentEvent.ReasoningDelta(delta));
			}
		}

		@Override
		public void onToolCall() {
			endReasoning();
		}

		private void endReasoning() {
			if (reasoning) {
				reasoning = false;
				emit(new AgentEvent.ReasoningEnd((lastReasoningNs - reasoningStartNs) / 1_000_000L));
			}
			// Output has begun, so any later reasoning is timed from its own start.
			reasoningStartNs = 0;
		}
	}

	public record RunResult(int steps, String finalText, AgentEvent.StopReason reason) {}

	private record ProviderCallResult(
			LlmResponse response,
			AgentEvent.StopReason stopReason,
			boolean overflowCompacted,
			boolean streamedText
	) {
		static ProviderCallResult ok(LlmResponse response, boolean overflowCompacted, boolean streamedText) {
			return new ProviderCallResult(response, null, overflowCompacted, streamedText);
		}

		static ProviderCallResult stopped(AgentEvent.StopReason reason, boolean overflowCompacted) {
			return new ProviderCallResult(null, reason, overflowCompacted, false);
		}
	}
}
