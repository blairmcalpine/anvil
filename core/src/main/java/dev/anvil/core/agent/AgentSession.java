package dev.anvil.core.agent;

import dev.anvil.core.message.Message;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.provider.LlmProvider;
import dev.anvil.core.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Pure-Java session controller wrapping {@link AgentLoop} with explicit lifecycle states,
 * resumable continuation after transient errors/cancels, and mid-run steering.
 */
public final class AgentSession {

	public enum State {
		IDLE,
		RUNNING,
		RETRYING,
		STOPPED,
		ERROR
	}

	private final AgentLoop loop;
	private final Consumer<AgentEvent> listener;
	private final AtomicReference<State> state = new AtomicReference<>(State.IDLE);
	private final AtomicBoolean activeRun = new AtomicBoolean(false);
	private final Queue<String> steerQueue = new ConcurrentLinkedQueue<>();
	private volatile AtomicBoolean activeCancel = new AtomicBoolean(false);
	private volatile String lastError = "";
	private volatile int estimatedTokens = 0;

	public AgentSession(
			LlmProvider provider,
			ToolRegistry tools,
			PermissionPolicy permissions,
			AgentConfig config,
			Consumer<AgentEvent> listener
	) {
		this.listener = listener != null ? listener : e -> {};
		this.loop = new AgentLoop(provider, tools, permissions, config, this::handleEvent);
	}

	/** @param setups read before every request, so a model switch applies to a run in progress */
	public AgentSession(
			Supplier<AgentSetup> setups,
			ToolRegistry tools,
			PermissionPolicy permissions,
			Consumer<AgentEvent> listener
	) {
		this.listener = listener != null ? listener : e -> {};
		this.loop = new AgentLoop(setups, tools, permissions, this::handleEvent);
	}

	public State state() {
		return state.get();
	}

	public boolean isRunning() {
		return activeRun.get();
	}

	public boolean canResume() {
		State current = state.get();
		return !activeRun.get()
				&& !loop.history().isEmpty()
				&& (current == State.ERROR || current == State.STOPPED);
	}

	/**
	 * Starts a new turn with {@code prompt}.
	 *
	 * @throws IllegalStateException if a run is already active.
	 */
	public AgentLoop.RunResult send(String prompt) {
		Objects.requireNonNull(prompt, "prompt must not be null");
		if (prompt.isBlank()) {
			throw new IllegalArgumentException("prompt must not be blank");
		}
		if (!activeRun.compareAndSet(false, true)) {
			throw new IllegalStateException("Session is already running.");
		}
		AtomicBoolean cancel = new AtomicBoolean(false);
		activeCancel = cancel;
		lastError = "";
		transition(State.RUNNING);
		try {
			AgentLoop.RunResult result = loop.run(prompt, cancel, this::drainSteers);
			updateTokenEstimate();
			applyEndState(result.reason());
			return result;
		} catch (RuntimeException e) {
			lastError = e.getMessage() != null && !e.getMessage().isBlank()
					? e.getMessage()
					: e.getClass().getSimpleName();
			updateTokenEstimate();
			transition(State.ERROR);
			throw e;
		} finally {
			// Anything still queued missed this run; delivering it with a later prompt would be a surprise.
			dropSteers();
			activeRun.set(false);
		}
	}

	/**
	 * Resumes from the existing durable history without appending a fake user message.
	 */
	public AgentLoop.RunResult resume() {
		if (!activeRun.compareAndSet(false, true)) {
			throw new IllegalStateException("Session is already running.");
		}
		State current = state.get();
		if (loop.history().isEmpty() || (current != State.ERROR && current != State.STOPPED)) {
			activeRun.set(false);
			throw new IllegalStateException("Nothing to resume.");
		}
		AtomicBoolean cancel = new AtomicBoolean(false);
		activeCancel = cancel;
		lastError = "";
		transition(State.RUNNING);
		try {
			AgentLoop.RunResult result = loop.continueRun(cancel, this::drainSteers);
			updateTokenEstimate();
			applyEndState(result.reason());
			return result;
		} catch (RuntimeException e) {
			lastError = e.getMessage() != null && !e.getMessage().isBlank()
					? e.getMessage()
					: e.getClass().getSimpleName();
			updateTokenEstimate();
			transition(State.ERROR);
			throw e;
		} finally {
			// Anything still queued missed this run; delivering it with a later prompt would be a surprise.
			dropSteers();
			activeRun.set(false);
		}
	}

	/**
	 * Queues a follow-up user message to be delivered after the active tool batch finishes
	 * (or before completing a turn with no tool calls). Does not interrupt a retry sleep.
	 */
	public void steer(String message) {
		Objects.requireNonNull(message, "message must not be null");
		if (message.isBlank()) {
			throw new IllegalArgumentException("message must not be blank");
		}
		steerQueue.add(message);
	}

	/** Withdraws a follow-up. Returns false if the run has already taken it. */
	public boolean unsteer(String message) {
		return steerQueue.remove(message);
	}

	/** Cancels the run. Queued follow-ups are dropped and reported as {@link AgentEvent.SteersDropped}. */
	public void stop() {
		activeCancel.set(true);
		dropSteers();
	}

	public void clear() {
		if (activeRun.get()) {
			throw new IllegalStateException("Cannot clear history while a run is active. Stop it first.");
		}
		steerQueue.clear();
		loop.clearHistory();
		lastError = "";
		estimatedTokens = 0;
		transition(State.IDLE);
	}

	public void restoreHistory(List<Message> messages) {
		if (activeRun.get()) {
			throw new IllegalStateException("Cannot restore history while a run is active.");
		}
		Objects.requireNonNull(messages, "messages must not be null");
		loop.replaceHistory(messages);
		updateTokenEstimate();
		transition(messages.isEmpty() ? State.IDLE : State.STOPPED);
	}

	public Snapshot snapshot() {
		List<Message> hist = loop.history();
		return new Snapshot(
				state.get(),
				hist.size(),
				estimatedTokens,
				steerQueue.size(),
				lastError,
				canResume()
		);
	}

	public List<Message> history() {
		return loop.history();
	}

	private void dropSteers() {
		List<String> dropped = pollSteers();
		if (!dropped.isEmpty()) {
			listener.accept(new AgentEvent.SteersDropped(dropped));
		}
	}

	private List<String> drainSteers() {
		return activeCancel.get() ? List.of() : pollSteers();
	}

	private List<String> pollSteers() {
		List<String> drained = new ArrayList<>();
		String next;
		while ((next = steerQueue.poll()) != null) {
			drained.add(next);
		}
		return drained;
	}

	private void handleEvent(AgentEvent event) {
		switch (event) {
			case AgentEvent.RetryScheduled r -> transition(State.RETRYING);
			case AgentEvent.RetryStarted r -> transition(State.RUNNING);
			case AgentEvent.TurnStart t -> {
				transition(State.RUNNING);
				// Every step, so the player can watch a long run fill up.
				updateTokenEstimate();
			}
			case AgentEvent.AssistantText t -> transition(State.RUNNING);
			case AgentEvent.ToolCallStart t -> transition(State.RUNNING);
			case AgentEvent.Error err -> lastError = err.message();
			default -> {
			}
		}
		listener.accept(event);
	}

	private void applyEndState(AgentEvent.StopReason reason) {
		State next = switch (reason) {
			case COMPLETED -> State.IDLE;
			case CANCELLED, MAX_STEPS -> State.STOPPED;
			case ERROR -> State.ERROR;
		};
		transition(next);
	}

	private void transition(State next) {
		State prev = state.getAndSet(next);
		if (prev != next) {
			listener.accept(new AgentEvent.StateChanged(next));
		}
	}

	private void updateTokenEstimate() {
		estimatedTokens = loop.contextTokens();
	}

	public record Snapshot(
			State state,
			int messageCount,
			int estimatedTokens,
			int queuedSteers,
			String lastError,
			boolean canResume
	) {}
}
