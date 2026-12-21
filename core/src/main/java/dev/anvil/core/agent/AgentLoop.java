package dev.anvil.core.agent;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.provider.LlmProvider;
import dev.anvil.core.provider.LlmRequest;
import dev.anvil.core.provider.LlmResponse;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Minimal, explicit agent loop modeled after pi and opencode:
 *
 * <pre>
 *   while not done:
 *     1. compact history if over budget
 *     2. call LLM provider with canonical messages + tool specs
 *     3. emit assistant text and append message
 *     4. if no tool calls -&gt; done
 *     5. for each tool call: check permission -&gt; execute -&gt; truncate -&gt; append tool result
 * </pre>
 */
public final class AgentLoop {

	private final LlmProvider provider;
	private final ToolRegistry tools;
	private final PermissionPolicy permissions;
	private final AgentConfig config;
	private final Consumer<AgentEvent> listener;
	private final Object historyLock = new Object();
	private final List<Message> history = new ArrayList<>();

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
	}

	public List<Message> history() {
		synchronized (historyLock) {
			return List.copyOf(history);
		}
	}

	public void clearHistory() {
		synchronized (historyLock) {
			history.clear();
		}
	}

	public RunResult run(String userPrompt, AtomicBoolean cancelled) {
		Objects.requireNonNull(userPrompt, "userPrompt must not be null");
		if (userPrompt.isBlank()) {
			throw new IllegalArgumentException("userPrompt must not be blank");
		}
		AtomicBoolean abort = cancelled != null ? cancelled : new AtomicBoolean(false);
		appendHistory(Message.user(userPrompt));

		int steps = 0;
		String lastText = "";

		while (steps < config.maxSteps()) {
			if (abort.get()) {
				return finish(steps, lastText, AgentEvent.StopReason.CANCELLED);
			}

			steps++;
			List<Message> requestMessages = compactAndSnapshot();

			emit(new AgentEvent.TurnStart(steps, requestMessages.size()));

			LlmRequest request = new LlmRequest(
					config.systemPrompt(),
					requestMessages,
					tools.specs(),
					config.maxOutputTokens()
			);

			LlmResponse response;
			try {
				response = provider.complete(request, abort);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return finish(steps, lastText, AgentEvent.StopReason.CANCELLED);
			} catch (Exception e) {
				if (abort.get()) {
					return finish(steps, lastText, AgentEvent.StopReason.CANCELLED);
				}
				String msg = e.getMessage() != null && !e.getMessage().isBlank()
						? e.getMessage()
						: e.getClass().getSimpleName();
				emit(new AgentEvent.Error(msg));
				return finish(steps, lastText, AgentEvent.StopReason.ERROR);
			}

			if (response == null) {
				emit(new AgentEvent.Error("Provider returned null response."));
				return finish(steps, lastText, AgentEvent.StopReason.ERROR);
			}

			Message assistantMsg = Message.assistant(response.blocks());
			String text = assistantMsg.plainText();
			List<ContentBlock.ToolCall> toolCalls = assistantMsg.toolCalls();

			// Do not persist completely empty assistant messages (e.g. SAFETY / content_filter blocks),
			// as sending empty content/parts back fails with 400 on Anthropic and Gemini.
			if (text.isEmpty() && toolCalls.isEmpty()) {
				return finish(steps, lastText, AgentEvent.StopReason.COMPLETED);
			}

			appendHistory(assistantMsg);

			if (!text.isEmpty()) {
				lastText = text;
				emit(new AgentEvent.AssistantText(text));
			}

			if (toolCalls.isEmpty()) {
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
		}

		return finish(steps, lastText, AgentEvent.StopReason.MAX_STEPS);
	}

	private List<Message> compactAndSnapshot() {
		AgentEvent.CompactionPerformed compactionEvent = null;
		List<Message> snapshot;
		synchronized (historyLock) {
			ContextManager.CompactionResult compaction = ContextManager.compactIfNeeded(
					history,
					config.contextTokenBudget(),
					config.keepRecentMessages()
			);
			if (compaction.compacted()) {
				int before = history.size();
				history.clear();
				history.addAll(compaction.messages());
				compactionEvent = new AgentEvent.CompactionPerformed(
						before,
						history.size(),
						compaction.estimatedTokensBefore()
				);
			}
			snapshot = List.copyOf(history);
		}
		if (compactionEvent != null) {
			emit(compactionEvent);
		}
		return snapshot;
	}

	private void appendHistory(Message message) {
		synchronized (historyLock) {
			history.add(message);
		}
	}

	private void executeToolCall(ContentBlock.ToolCall call, AtomicBoolean abort) {
		emit(new AgentEvent.ToolCallStart(call.id(), call.name(), call.arguments()));
		long start = System.currentTimeMillis();

		Optional<Tool> maybeTool = tools.get(call.name());
		ToolResult result;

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
				try {
					ToolContext ctx = new ToolContext(abort, msg -> emit(new AgentEvent.AssistantText("[tool] " + msg)));
					result = tool.execute(call.arguments(), ctx);
					if (result == null) {
						result = ToolResult.ok("");
					}
				} catch (Exception e) {
					String err = e.getMessage() != null && !e.getMessage().isBlank()
							? e.getMessage()
							: e.getClass().getSimpleName();
					result = ToolResult.error("Tool failed: " + err);
				}
			}
		}

		result = result.truncateTo(config.maxToolOutputChars());
		long elapsed = System.currentTimeMillis() - start;

		appendHistory(Message.toolResult(call.id(), call.name(), result.text(), result.isError(), result.images()));
		emit(new AgentEvent.ToolCallEnd(call.id(), call.name(), result, elapsed));
	}

	private RunResult finish(int steps, String finalText, AgentEvent.StopReason reason) {
		emit(new AgentEvent.TurnEnd(steps, finalText, reason));
		return new RunResult(steps, finalText, reason);
	}

	private void emit(AgentEvent event) {
		listener.accept(event);
	}

	public record RunResult(int steps, String finalText, AgentEvent.StopReason reason) {}
}
