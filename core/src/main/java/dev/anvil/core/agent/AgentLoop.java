package dev.anvil.core.agent;

import com.google.gson.JsonObject;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.provider.ErrorClassifier;
import dev.anvil.core.provider.LlmProvider;
import dev.anvil.core.provider.LlmRequest;
import dev.anvil.core.provider.LlmResponse;
import dev.anvil.core.provider.ProviderException;
import dev.anvil.core.provider.StreamListener;
import dev.anvil.core.session.SessionHistory;
import dev.anvil.core.tool.OutputLimit;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolArguments;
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
import java.util.UUID;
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
 *     3. if the reply is empty -&gt; nudge the model, a limited number of times
 *     4. emit assistant text and append message
 *     5. if the output limit cut it off -&gt; fail its tool calls unrun and ask it to continue
 *     6. if no tool calls -&gt; drain any queued steer messages, else done
 *     7. for each tool call: repair and validate -&gt; doom-loop check -&gt; permission -&gt; execute -&gt;
 *        truncate -&gt; append result
 *     8. drain any queued steer messages before next step
 * </pre>
 */
public final class AgentLoop {

	private static final Set<String> POLLING_TOOLS = Set.of("get_recent_chat");

	/** Most recent conversation compaction keeps verbatim, as in opencode and pi. */
	private static final int MAX_KEEP_RECENT_TOKENS = 15_000;
	/** Continuations in a row after a cut-off or blank reply before giving up, as in opencode. */
	private static final int MAX_OUTPUT_CONTINUATIONS = 2;
	private static final int MAX_EMPTY_NUDGES = 2;
	/** Gemini's stop reason for a call it could not parse. */
	private static final String MALFORMED_CALL = "MALFORMED_FUNCTION_CALL";

	/** Marks messages Anvil adds itself, so the model does not take them for the player's words. */
	private static final String NOTICE = SessionHistory.AUTOMATIC_NOTICE;
	private static final String CONTINUE_AFTER_OUTPUT_LIMIT = NOTICE
			+ "Your last response hit the output token limit. Do not apologize, recap, or repeat yourself. "
			+ "Break the remaining work into smaller pieces.";
	private static final String CONTINUE_AFTER_EMPTY_RESPONSE = NOTICE
			+ "Your previous response had no visible output. Continue and produce a visible response.";
	private static final String CONTINUE_AFTER_MALFORMED_CALL = NOTICE
			+ "Your tool call could not be parsed, so nothing ran. Call it again with valid JSON arguments.";
	private static final String LAST_STEP = NOTICE
			+ "This is your last step: tools won't run. Reply with what you did, what's left, and what to do next.";
	private static final String CONTINUE_AFTER_PAUSE = NOTICE + SessionHistory.CONTINUE;

	private final Supplier<AgentSetup> setups;
	/** Replaced only between steps, so one request is built and sent with a single setup. */
	private volatile AgentSetup setup;
	private volatile LlmProvider provider;
	private volatile AgentConfig config;
	private LlmCompactor compactor;
	private final ToolRegistry tools;
	private final PermissionPolicy permissions;
	private final Consumer<AgentEvent> listener;
	private final Object historyLock = new Object();
	private final List<Message> history = new ArrayList<>();
	private final Deque<String> recentCallSignatures = new ArrayDeque<>();
	/** Lets the provider route this conversation's requests to the same prompt cache. */
	private final String sessionId = UUID.randomUUID().toString();
	/** The last reply the provider gave a size for, and that size. Guarded by {@code historyLock}. */
	private Message measuredReply;
	private int measuredTokens;
	/** Set by a failed summary call, so a slow or broken provider costs at most one timeout per run. */
	private boolean summaryFailed;

	public AgentLoop(
			LlmProvider provider,
			ToolRegistry tools,
			PermissionPolicy permissions,
			AgentConfig config,
			Consumer<AgentEvent> listener
	) {
		this(fixed(new AgentSetup(provider, config)), tools, permissions, listener);
	}

	public AgentLoop(
			Supplier<AgentSetup> setups,
			ToolRegistry tools,
			PermissionPolicy permissions,
			Consumer<AgentEvent> listener
	) {
		this.setups = Objects.requireNonNull(setups, "setups must not be null");
		this.tools = Objects.requireNonNull(tools, "tools must not be null");
		this.permissions = Objects.requireNonNull(permissions, "permissions must not be null");
		this.listener = listener != null ? listener : e -> {};
		adoptSetup();
	}

	private static Supplier<AgentSetup> fixed(AgentSetup setup) {
		return () -> setup;
	}

	private void adoptSetup() {
		AgentSetup next = Objects.requireNonNull(setups.get(), "setup must not be null");
		if (next == setup) {
			return;
		}
		setup = next;
		provider = next.provider();
		config = next.config();
		compactor = new LlmCompactor(provider, config);
		// A failure to summarize was the previous model's.
		summaryFailed = false;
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
			measuredReply = null;
		}
	}

	public void replaceHistory(List<Message> messages) {
		Objects.requireNonNull(messages, "messages must not be null");
		synchronized (historyLock) {
			history.clear();
			history.addAll(messages);
			recentCallSignatures.clear();
			measuredReply = null;
		}
	}

	/** How large the next request is: the provider's last count plus an estimate of what was added since. */
	public int contextTokens() {
		List<Message> source = history();
		return contextTokens(source, ContextManager.pruneImages(source, config.maxRetainedImages()));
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
		int cutOffReplies = 0;
		int emptyReplies = 0;
		resumeWithUserMessage();
		adoptSetup();

		while (steps < config.maxSteps()) {
			adoptSetup();
			if (abort.get()) {
				return finish(steps, lastText, AgentEvent.StopReason.CANCELLED);
			}

			List<Message> requestMessages = compactPruneAndSnapshot(abort);
			if (abort.get()) {
				return finish(steps, lastText, AgentEvent.StopReason.CANCELLED);
			}
			steps++;
			// A one-step limit would otherwise never run a tool at all.
			boolean lastStep = steps == config.maxSteps() && steps > 1;
			emit(new AgentEvent.TurnStart(steps, requestMessages.size()));

			ProviderCallResult callResult = callWithRetry(requestMessages, abort, overflowRecoveryAttempted, lastStep);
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
			boolean cutOff = isOutputLimit(response.stopReason());

			// Never persist a reply with nothing to show: sending empty content back fails with 400 on
			// Anthropic and Gemini.
			if (text.isBlank() && toolCalls.isEmpty()) {
				boolean retry = cutOff
						? cutOffReplies++ < MAX_OUTPUT_CONTINUATIONS
						: !isBlocked(response.stopReason()) && emptyReplies++ < MAX_EMPTY_NUDGES;
				if (!retry) {
					emit(new AgentEvent.Error(emptyResponseMessage(response.stopReason()), detail(response)));
					return finish(steps, lastText, AgentEvent.StopReason.ERROR);
				}
				if (steps < config.maxSteps() && !appendSteers(drainSteers)) {
					appendHistory(Message.user(cutOff ? CONTINUE_AFTER_OUTPUT_LIMIT : emptyReplyNudge(response.stopReason())));
				}
				continue;
			}
			// The provider dropped a call it could not parse, leaving only the text that introduced it.
			boolean lostCall = toolCalls.isEmpty() && response.stopReason().startsWith(MALFORMED_CALL);
			if (!lostCall) {
				emptyReplies = 0;
			}

			appendHistory(assistantMsg);
			recordUsage(assistantMsg, response.usage());

			if (!text.isEmpty()) {
				lastText = text;
				if (!callResult.streamedText) {
					emit(new AgentEvent.AssistantText(text));
				}
			}

			if (cutOff) {
				// Its arguments may be half written even where they parse, so none of the calls can run.
				for (ContentBlock.ToolCall call : toolCalls) {
					skipToolCall(call, "Not executed: the reply hit the output token limit, so the arguments may be "
							+ "truncated. Call it again with complete arguments, in smaller pieces if needed.");
				}
				if (cutOffReplies++ >= MAX_OUTPUT_CONTINUATIONS) {
					emit(new AgentEvent.Error(
							"The model kept running out of output tokens, so its reply is incomplete.", detail(response)));
					return finish(steps, lastText, AgentEvent.StopReason.ERROR);
				}
				if (steps < config.maxSteps() && !appendSteers(drainSteers) && toolCalls.isEmpty()) {
					appendHistory(Message.user(CONTINUE_AFTER_OUTPUT_LIMIT));
				}
				continue;
			}
			cutOffReplies = 0;

			if (lostCall && emptyReplies++ < MAX_EMPTY_NUDGES) {
				if (steps < config.maxSteps() && !appendSteers(drainSteers)) {
					appendHistory(Message.user(CONTINUE_AFTER_MALFORMED_CALL));
				}
				continue;
			}
			if (toolCalls.isEmpty() && (lostCall || isBlocked(response.stopReason()))) {
				emit(new AgentEvent.Error(lostCall
						? "The model kept sending a tool call that could not be read."
						: "The provider's safety filter cut the reply short.", detail(response)));
				return finish(steps, lastText, AgentEvent.StopReason.ERROR);
			}

			if (toolCalls.isEmpty()) {
				if (lastStep) {
					return finish(steps, lastText, AgentEvent.StopReason.MAX_STEPS);
				}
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
				if (lastStep) {
					skipToolCall(toolCalls.get(i), "Not executed: tools are disabled on the last step.");
				} else {
					executeToolCall(toolCalls.get(i), abort);
				}
			}

			if (!lastStep) {
				appendSteers(drainSteers);
			}
		}

		return finish(steps, lastText, AgentEvent.StopReason.MAX_STEPS);
	}

	/** A wrap-up or cut-off reply ends the history, and current Claude models will not continue their own. */
	private void resumeWithUserMessage() {
		synchronized (historyLock) {
			if (!history.isEmpty() && history.getLast().role() == Role.ASSISTANT && history.getLast().toolCalls().isEmpty()) {
				history.add(Message.user(CONTINUE_AFTER_PAUSE));
			}
		}
	}

	private void recordUsage(Message reply, LlmResponse.Usage usage) {
		// A server that reports only the output side says nothing about the context size.
		if (usage.inputTokens() + usage.cacheReadTokens() + usage.cacheWriteTokens() == 0) {
			return;
		}
		synchronized (historyLock) {
			measuredReply = reply;
			measuredTokens = usage.contextTokens();
		}
	}

	/** As in pi: the last real usage, plus an estimate for the messages after that reply. */
	private int contextTokens(List<Message> source, List<Message> outbound) {
		synchronized (historyLock) {
			if (measuredReply != null) {
				for (int i = source.size() - 1; i >= 0; i--) {
					if (source.get(i) == measuredReply) {
						return measuredTokens + ContextManager.estimateTokens(outbound.subList(i + 1, outbound.size()));
					}
				}
			}
		}
		return overheadTokens() + ContextManager.estimateTokens(outbound);
	}

	private int overheadTokens() {
		return ContextManager.estimateTokens(config.systemPrompt(), tools.specs());
	}

	private ProviderCallResult callWithRetry(
			List<Message> initialMessages,
			AtomicBoolean abort,
			boolean overflowRecoveryAlreadyAttempted,
			boolean lastStep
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
					lastStep ? withLastStepNotice(currentMessages) : currentMessages,
					tools.specs(),
					config.maxOutputTokens(),
					sessionId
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
					emit(new AgentEvent.RetryStarted(attempt, policy.maxAttempts()));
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

	/** Sent with the last request only, so it does not linger in the history of a resumed run. */
	private static List<Message> withLastStepNotice(List<Message> messages) {
		List<Message> result = new ArrayList<>(messages);
		result.add(Message.user(LAST_STEP));
		return result;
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
		int tokens = contextTokens(source, pruned);
		if (tokens > config.contextTokenBudget()) {
			compact(source, pruned, keepRecentTokens(), tokens, abort);
		}
		return ContextManager.pruneImages(history(), config.maxRetainedImages());
	}

	private List<Message> forceCompactAndSnapshot(AtomicBoolean abort) {
		List<Message> source = history();
		int tokens = contextTokens(source, source);
		return compact(source, source, keepRecentTokens() / 2, tokens, abort) ? history() : null;
	}

	/** The budget left for messages once the system prompt and tools are paid for. */
	private int messageBudget() {
		// A budget set smaller than the fixed overhead still has to leave something to work with.
		return Math.max(config.contextTokenBudget() - overheadTokens(), config.contextTokenBudget() / 4);
	}

	private int keepRecentTokens() {
		return config.keepRecentTokens() > 0
				? config.keepRecentTokens()
				: Math.min(MAX_KEEP_RECENT_TOKENS, messageBudget() / 3);
	}

	/**
	 * Replaces the durable history {@code source} with a compacted form of {@code input}. The
	 * summarization call runs outside the history lock so readers are never blocked on the network.
	 */
	private boolean compact(
			List<Message> source,
			List<Message> input,
			int keepRecentTokens,
			int tokensBefore,
			AtomicBoolean abort
	) {
		List<Message> replacement = null;
		AgentEvent.CompactionMethod method = AgentEvent.CompactionMethod.HEURISTIC;
		if (config.llmCompaction() && !summaryFailed) {
			boolean[] called = {false};
			replacement = compactor.compact(input, keepRecentTokens, messageBudget(), abort, () -> {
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
			ContextManager.CompactionResult result = ContextManager.forceCompact(input, keepRecentTokens, tokensBefore);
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
			// The provider's count described the history before this.
			measuredReply = null;
		}
		emit(new AgentEvent.CompactionPerformed(source.size(), replacement.size(), tokensBefore, method));
		return true;
	}

	private void appendHistory(Message message) {
		synchronized (historyLock) {
			history.add(message);
		}
	}

	private boolean isDoomLoop(ContentBlock.ToolCall call, JsonObject arguments) {
		int threshold = config.doomLoopThreshold();
		if (threshold <= 1 || POLLING_TOOLS.contains(call.name())) {
			return false;
		}
		String sig = call.name() + ":" + ContextManager.canonicalJson(arguments) + call.argumentsError();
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

	/** Answers a call that must not run, so the history stays valid and the player sees what happened. */
	private void skipToolCall(ContentBlock.ToolCall call, String reason) {
		emit(new AgentEvent.ToolCallStart(call.id(), call.name(), call.arguments()));
		ToolResult result = ToolResult.error(reason);
		appendHistory(Message.toolResult(call.id(), call.name(), result.text(), true));
		emit(new AgentEvent.ToolCallEnd(call.id(), call.name(), result, 0));
	}

	private void executeToolCall(ContentBlock.ToolCall call, AtomicBoolean abort) {
		Optional<Tool> maybeTool = tools.get(call.name());
		ToolArguments.Checked checked = !call.argumentsError().isEmpty()
				? new ToolArguments.Checked(call.arguments(), "Invalid arguments for tool '" + call.name() + "': "
						+ call.argumentsError() + ". Call it again with a valid JSON object.")
				: maybeTool.map(tool -> ToolArguments.check(tool.name(), call.arguments(), tool.parametersSchema()))
						.orElseGet(() -> new ToolArguments.Checked(call.arguments(), ""));
		JsonObject arguments = checked.arguments();

		emit(new AgentEvent.ToolCallStart(call.id(), call.name(), arguments));
		long start = System.currentTimeMillis();

		ToolResult result;
		try {
			if (isDoomLoop(call, arguments)) {
				emit(new AgentEvent.DoomLoopDetected(call.name(), config.doomLoopThreshold()));
				result = ToolResult.error(
						"Repeated identical tool call '" + call.name() + "' " + config.doomLoopThreshold()
								+ " times in a row. Stop repeating it and try a different approach or explain the blocker."
				);
			} else if (maybeTool.isEmpty()) {
				result = ToolResult.error("Unknown tool: " + call.name());
			} else if (!checked.error().isEmpty()) {
				result = ToolResult.error(checked.error());
			} else {
				Tool tool = maybeTool.get();
				// Checked with the repaired arguments, since those are what will run.
				PermissionPolicy.Verdict verdict = permissions.check(tool.permissionKind(), tool.name(), arguments);
				emit(new AgentEvent.PermissionChecked(tool.name(), tool.permissionKind(), verdict.allowed()));

				if (!verdict.allowed()) {
					result = ToolResult.error(verdict.message());
				} else {
					ToolContext ctx = new ToolContext(
							abort, msg -> emit(new AgentEvent.ToolProgress(call.id(), call.name(), msg)));
					result = tool.execute(arguments, ctx);
					if (result == null) {
						result = ToolResult.ok("");
					}
				}
			}
		} catch (Exception e) {
			String err = e.getMessage() != null && !e.getMessage().isBlank()
					? e.getMessage()
					: e.getClass().getSimpleName();
			result = ToolResult.error("Tool failed: " + err);
		}

		OutputLimit limit = maybeTool.map(Tool::outputLimit).orElse(OutputLimit.DEFAULT);
		result = result.truncateTo(
				limit.maxChars() > 0 ? limit.maxChars() : config.maxToolOutputChars(), limit.keep(), limit.hint());
		long elapsed = System.currentTimeMillis() - start;

		appendHistory(Message.toolResult(call.id(), call.name(), result.text(), result.isError(), result.images()));
		emit(new AgentEvent.ToolCallEnd(call.id(), call.name(), result, elapsed));
	}

	/** Gemini drops a call it cannot parse and reports only why it stopped. */
	private static String emptyReplyNudge(String stopReason) {
		return stopReason.startsWith(MALFORMED_CALL)
				? CONTINUE_AFTER_MALFORMED_CALL
				: CONTINUE_AFTER_EMPTY_RESPONSE;
	}

	private static boolean isOutputLimit(String stopReason) {
		String reason = stopReason.toLowerCase(Locale.ROOT);
		return reason.equals("length") || reason.contains("max_tokens") || reason.contains("context_window_exceeded");
	}

	private static boolean isBlocked(String stopReason) {
		String reason = stopReason.toLowerCase(Locale.ROOT);
		return reason.contains("safety") || reason.contains("filter") || reason.contains("refusal")
				|| reason.contains("recitation") || reason.contains("blocked") || reason.contains("prohibited");
	}

	private static String detail(LlmResponse response) {
		return "finishReason=" + response.stopReason()
				+ ", in=" + response.usage().inputTokens()
				+ ", out=" + response.usage().outputTokens();
	}

	private static String emptyResponseMessage(String stopReason) {
		if (isOutputLimit(stopReason)) {
			return "The model ran out of output tokens before replying.";
		}
		if (isBlocked(stopReason)) {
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
		/** Keeps the chunks of one stretch of tool calls from each announcing it. */
		private boolean callingTool;
		private boolean streamedText;

		@Override
		public void onText(String delta) {
			if (delta != null && !delta.isEmpty()) {
				endReasoning();
				callingTool = false;
				streamedText = true;
				emit(new AgentEvent.TextDelta(delta));
			}
		}

		@Override
		public void onReasoning(String delta) {
			lastReasoningNs = System.nanoTime();
			callingTool = false;
			if (!reasoning) {
				reasoning = true;
				if (reasoningStartNs == 0) {
					reasoningStartNs = lastReasoningNs;
				}
				emit(new AgentEvent.ModelActivity(AgentEvent.ModelActivity.Phase.REASONING));
			}
			if (delta != null && !delta.isEmpty()) {
				emit(new AgentEvent.ReasoningDelta(delta));
			}
		}

		@Override
		public void onToolCall() {
			endReasoning();
			if (!callingTool) {
				callingTool = true;
				emit(new AgentEvent.ModelActivity(AgentEvent.ModelActivity.Phase.TOOL_CALL));
			}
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
