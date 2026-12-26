package dev.anvil.core.agent;

import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.ToolResult;

import java.util.List;
import java.util.Objects;

/**
 * Typed event stream emitted by {@link AgentLoop} and {@link AgentSession}.
 * UI overlays, chat printers, and JSONL session logs all subscribe to this same stream.
 */
public sealed interface AgentEvent permits
		AgentEvent.TurnStart,
		AgentEvent.TextDelta,
		AgentEvent.ReasoningDelta,
		AgentEvent.ReasoningEnd,
		AgentEvent.AssistantText,
		AgentEvent.ToolCallStart,
		AgentEvent.ToolCallEnd,
		AgentEvent.ToolProgress,
		AgentEvent.PermissionChecked,
		AgentEvent.CompactionStarted,
		AgentEvent.CompactionPerformed,
		AgentEvent.RetryScheduled,
		AgentEvent.RetryStarted,
		AgentEvent.ModelActivity,
		AgentEvent.DoomLoopDetected,
		AgentEvent.SteersDropped,
		AgentEvent.StateChanged,
		AgentEvent.SteerDelivered,
		AgentEvent.TurnEnd,
		AgentEvent.Error {

	String type();

	record TurnStart(int step, int messageCount) implements AgentEvent {
		@Override
		public String type() {
			return "turn_start";
		}
	}

	record TextDelta(String delta) implements AgentEvent {
		public TextDelta {
			delta = delta == null ? "" : delta;
		}

		@Override
		public String type() {
			return "text_delta";
		}
	}

	/** Streamed reasoning, or a summary of it when that is all the provider shares. */
	record ReasoningDelta(String delta) implements AgentEvent {
		public ReasoningDelta {
			delta = delta == null ? "" : delta;
		}

		@Override
		public String type() {
			return "reasoning_delta";
		}
	}

	/** The model stopped reasoning. Also sent when it reasoned without sharing any text. */
	record ReasoningEnd(long durationMs) implements AgentEvent {
		@Override
		public String type() {
			return "reasoning_end";
		}
	}

	record AssistantText(String text) implements AgentEvent {
		public AssistantText {
			text = text == null ? "" : text;
		}

		@Override
		public String type() {
			return "assistant_text";
		}
	}

	record ToolCallStart(String callId, String toolName, JsonObject arguments) implements AgentEvent {
		public ToolCallStart {
			Objects.requireNonNull(callId, "callId must not be null");
			Objects.requireNonNull(toolName, "toolName must not be null");
			arguments = arguments == null ? new JsonObject() : arguments.deepCopy();
		}

		@Override
		public JsonObject arguments() {
			return arguments.deepCopy();
		}

		@Override
		public String type() {
			return "tool_call_start";
		}
	}

	record ToolCallEnd(String callId, String toolName, ToolResult result, long durationMs) implements AgentEvent {
		public ToolCallEnd {
			Objects.requireNonNull(callId, "callId must not be null");
			Objects.requireNonNull(toolName, "toolName must not be null");
			Objects.requireNonNull(result, "result must not be null");
		}

		@Override
		public String type() {
			return "tool_call_end";
		}
	}

	/** A status line a running tool reported through {@link dev.anvil.core.tool.ToolContext#log}. */
	record ToolProgress(String callId, String toolName, String message) implements AgentEvent {
		public ToolProgress {
			Objects.requireNonNull(callId, "callId must not be null");
			Objects.requireNonNull(toolName, "toolName must not be null");
			message = message == null ? "" : message;
		}

		@Override
		public String type() {
			return "tool_progress";
		}
	}

	record PermissionChecked(String toolName, PermissionKind kind, boolean allowed) implements AgentEvent {
		public PermissionChecked {
			Objects.requireNonNull(toolName, "toolName must not be null");
			Objects.requireNonNull(kind, "kind must not be null");
		}

		@Override
		public String type() {
			return "permission_checked";
		}
	}

	/** Emitted before an LLM summarization call, which can take a while. */
	record CompactionStarted(int estimatedTokensBefore) implements AgentEvent {
		@Override
		public String type() {
			return "compaction_started";
		}
	}

	record CompactionPerformed(
			int beforeMessages,
			int afterMessages,
			int estimatedTokensBefore,
			CompactionMethod method
	) implements AgentEvent {
		public CompactionPerformed {
			Objects.requireNonNull(method, "method must not be null");
		}

		@Override
		public String type() {
			return "compaction_performed";
		}
	}

	record RetryScheduled(int attempt, int maxAttempts, long delayMs, String reason) implements AgentEvent {
		public RetryScheduled {
			reason = reason == null ? "transient error" : reason;
		}

		@Override
		public String type() {
			return "retry_scheduled";
		}
	}

	/** The backoff is over and the request is being sent again. */
	record RetryStarted(int attempt, int maxAttempts) implements AgentEvent {
		@Override
		public String type() {
			return "retry_started";
		}
	}

	/** The model started on something that may show no output for a while. */
	record ModelActivity(Phase phase) implements AgentEvent {
		public enum Phase {
			REASONING,
			TOOL_CALL
		}

		public ModelActivity {
			Objects.requireNonNull(phase, "phase must not be null");
		}

		@Override
		public String type() {
			return "model_activity";
		}
	}

	record DoomLoopDetected(String toolName, int repeatCount) implements AgentEvent {
		public DoomLoopDetected {
			Objects.requireNonNull(toolName, "toolName must not be null");
		}

		@Override
		public String type() {
			return "doom_loop_detected";
		}
	}

	/** Follow-ups that were queued but never reached the model, so the player can send them again. */
	record SteersDropped(List<String> messages) implements AgentEvent {
		public SteersDropped {
			messages = List.copyOf(messages);
		}

		@Override
		public String type() {
			return "steers_dropped";
		}
	}

	record StateChanged(AgentSession.State state) implements AgentEvent {
		public StateChanged {
			Objects.requireNonNull(state, "state must not be null");
		}

		@Override
		public String type() {
			return "state_changed";
		}
	}

	/** A queued follow-up joined the conversation, so the model sees it on its next step. */
	record SteerDelivered(String message) implements AgentEvent {
		public SteerDelivered {
			Objects.requireNonNull(message, "message must not be null");
		}

		@Override
		public String type() {
			return "steer_delivered";
		}
	}

	record TurnEnd(int steps, String finalText, StopReason reason) implements AgentEvent {
		public TurnEnd {
			finalText = finalText == null ? "" : finalText;
			Objects.requireNonNull(reason, "reason must not be null");
		}

		@Override
		public String type() {
			return "turn_end";
		}
	}

	/**
	 * @param message plain-language summary for the player
	 * @param detail technical detail (status, redacted body) for an expandable section; may be empty
	 */
	record Error(String message, String detail) implements AgentEvent {
		public Error {
			message = message == null || message.isBlank() ? "Unknown error" : message;
			detail = detail == null || detail.equals(message) ? "" : detail;
		}

		public Error(String message) {
			this(message, "");
		}

		@Override
		public String type() {
			return "error";
		}
	}

	enum CompactionMethod {
		/** Deterministic clipping; LLM compaction is off, or backed off after a failure in this run. */
		HEURISTIC,
		/** Summarized by the configured provider. */
		LLM,
		/** LLM compaction is on but was not usable, so the heuristic ran instead. */
		HEURISTIC_FALLBACK
	}

	enum StopReason {
		COMPLETED,
		MAX_STEPS,
		CANCELLED,
		ERROR
	}
}
