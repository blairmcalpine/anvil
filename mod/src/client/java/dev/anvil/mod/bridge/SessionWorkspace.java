package dev.anvil.mod.bridge;

import dev.anvil.core.agent.AgentEvent;
import dev.anvil.core.agent.AgentSession;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.permission.PermissionRule;
import dev.anvil.core.session.SessionLog;
import dev.anvil.core.session.SessionSnapshotStore;
import dev.anvil.mod.ui.SessionTabs;
import dev.anvil.mod.ui.TranscriptStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The open session tabs and their agent runs, with no Minecraft dependencies. Tabs run independently;
 * user actions apply to the active tab.
 *
 * <p>{@code latest-session.json} keeps its single-conversation format and follows the active tab.
 */
public final class SessionWorkspace implements AutoCloseable {

	/** A freshly built agent for one tab. */
	public record Agent(AgentSession session, PermissionPolicy permissions) {}

	@FunctionalInterface
	public interface AgentFactory {
		Agent create(PermissionPolicy.ApprovalHandler approvals, Consumer<AgentEvent> listener);
	}

	private static final Logger LOG = Logger.getLogger(SessionWorkspace.class.getName());
	private static final int NO_TAB = 0;

	private final Path snapshotPath;
	private final Object snapshotLock = new Object();
	/** Held while undo or redo runs, so a run started meanwhile waits and then hears about it. */
	private final Object revertLock = new Object();
	private final SessionTabs<SessionTab> tabs = new SessionTabs<>(id -> new SessionTab());
	private final AtomicInteger threadCount = new AtomicInteger();
	private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "anvil-agent-loop-" + threadCount.incrementAndGet());
		t.setDaemon(true);
		return t;
	});

	private AgentFactory agentFactory;
	private IntFunction<SessionLog> logFactory;
	/** Tab whose conversation is in the snapshot file. Guarded by {@link #snapshotLock}. */
	private int snapshotOwner = NO_TAB;

	public SessionWorkspace(Path snapshotPath) {
		this.snapshotPath = Objects.requireNonNull(snapshotPath, "snapshotPath must not be null");
	}

	public List<SessionTabs.Tab<SessionTab>> tabs() {
		return tabs.list();
	}

	public SessionTabs.Tab<SessionTab> active() {
		return tabs.active();
	}

	public int activeIndex() {
		return tabs.activeIndex();
	}

	public boolean isAnyRunning() {
		return tabs.list().stream().anyMatch(tab -> tab.content().isRunning());
	}

	/**
	 * Rebuilds every tab's agent, keeping its conversation. The first call also restores the saved
	 * conversation into the active tab.
	 * Callers must not reconfigure while any tab is running.
	 *
	 * @param logs opens the event log for a tab id, and may return {@code null}
	 */
	public void configure(AgentFactory factory, IntFunction<SessionLog> logs) {
		boolean first = this.agentFactory == null;
		this.agentFactory = Objects.requireNonNull(factory, "factory must not be null");
		this.logFactory = Objects.requireNonNull(logs, "logs must not be null");
		for (SessionTabs.Tab<SessionTab> tab : tabs.list()) {
			attachAgent(tab);
		}
		if (first) {
			restoreSnapshot(tabs.active());
		}
	}

	public void newTab() {
		attachAgent(tabs.create());
	}

	public void switchTo(int tabId) {
		if (tabs.activate(tabId)) {
			persistIdleActiveTab();
		}
	}

	/** Closes a tab, stopping its run and discarding its conversation. */
	public void closeTab(int tabId) {
		synchronized (snapshotLock) {
			SessionTabs.Tab<SessionTab> removed = tabs.close(tabId).orElse(null);
			if (removed == null) {
				return;
			}
			SessionTab tab = removed.content();
			tab.closed = true;
			stop(tab);
			if (snapshotOwner == tabId) {
				deleteSnapshot();
			}
		}
		SessionTabs.Tab<SessionTab> active = tabs.active();
		if (active.content().session == null) {
			attachAgent(active);
		}
		persistIdleActiveTab();
	}

	public void ask(String prompt) {
		SessionTabs.Tab<SessionTab> target = tabs.active();
		SessionTab tab = target.content();
		AgentSession session = tab.session;
		if (session == null) {
			tab.transcript().add(TranscriptStore.EntryKind.ERROR,
					"Agent is not configured. Open Settings to configure a provider.");
			return;
		}
		if (tab.isRunning()) {
			tab.transcript().add(TranscriptStore.EntryKind.SYSTEM, "Already running. Send a steer message or press Stop.");
			return;
		}
		tabs.titleFromPrompt(target.id(), prompt);
		tab.transcript().add(TranscriptStore.EntryKind.USER, prompt);
		tab.request = new UndoHistory.Request(target.id());
		submit(tab, () -> {
			String note = takeWorldNote(tab);
			session.send(note.isEmpty() ? prompt : note + "\n\n" + prompt);
		});
	}

	public void resume() {
		SessionTab tab = tabs.active().content();
		AgentSession session = tab.session;
		if (!tab.canResume()) {
			tab.transcript().add(TranscriptStore.EntryKind.SYSTEM, "Nothing to resume.");
			return;
		}
		submit(tab, () -> {
			String note = takeWorldNote(tab);
			if (note.isEmpty()) {
				session.resume();
			} else {
				// Carrying on without saying so would build on blocks that are no longer there.
				session.send(note + "\n\nContinue where you left off.");
			}
		});
	}

	/** Queues a follow-up on the active tab's run, or starts a run if it is idle. */
	public void steer(String message) {
		SessionTab tab = tabs.active().content();
		if (!tab.isRunning()) {
			ask(message);
			return;
		}
		tab.transcript().add(TranscriptStore.EntryKind.USER, message);
		tab.session.steer(message);
		tab.transcript().add(TranscriptStore.EntryKind.SYSTEM, "Queued follow-up message.");
	}

	/**
	 * Runs an undo or redo. Refused while any tab runs, because they all edit the same world.
	 * Call off the game thread: it blocks until the world is restored.
	 */
	public UndoHistory.Outcome revert(Supplier<UndoHistory.Outcome> action) {
		synchronized (revertLock) {
			if (isAnyRunning()) {
				return UndoHistory.Outcome.refused(
						"Stop every running tab before using Undo or Redo: all tabs share one world.");
			}
			UndoHistory.Outcome outcome;
			try {
				outcome = action.get();
			} catch (RuntimeException e) {
				LOG.log(Level.WARNING, "Undo or redo failed", e);
				return UndoHistory.Outcome.refused("Undo or redo failed: " + e.getMessage());
			}
			if (outcome.modelNote() != null) {
				for (SessionTabs.Tab<SessionTab> tab : tabs.list()) {
					SessionTab content = tab.content();
					AgentSession session = content.session;
					if (session != null && !session.history().isEmpty()) {
						content.worldNote += (content.worldNote.isEmpty() ? "" : "\n") + "[Anvil note: " + outcome.modelNote() + "]";
					}
				}
			}
			return outcome;
		}
	}

	private String takeWorldNote(SessionTab tab) {
		synchronized (revertLock) {
			String note = tab.worldNote;
			tab.worldNote = "";
			return note;
		}
	}

	public void stop() {
		stop(tabs.active().content());
	}

	public void stopAll() {
		tabs.list().forEach(tab -> stop(tab.content()));
	}

	public void clearActive() {
		SessionTabs.Tab<SessionTab> target = tabs.active();
		SessionTab tab = target.content();
		AgentSession session = tab.session;
		if (session == null) {
			return;
		}
		if (tab.isRunning()) {
			tab.transcript().add(TranscriptStore.EntryKind.SYSTEM, "Cannot clear while running. Press Stop first.");
			return;
		}
		synchronized (snapshotLock) {
			session.clear();
			tab.worldNote = "";
			tab.transcript().clear();
			tabs.resetTitle(target.id());
			if (snapshotOwner == target.id() || snapshotOwner == NO_TAB) {
				deleteSnapshot();
			}
		}
	}

	/** Applies newly remembered rules to every open tab's policy. */
	public void allow(List<PermissionRule> rules) {
		for (SessionTabs.Tab<SessionTab> tab : tabs.list()) {
			PermissionPolicy permissions = tab.content().permissions;
			if (permissions != null) {
				permissions.addRules(rules);
			}
		}
	}

	@Override
	public void close() {
		stopAll();
		executor.shutdownNow();
		try {
			if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
				LOG.warning("Anvil agent executor did not terminate within 2 seconds");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		for (SessionTabs.Tab<SessionTab> tab : tabs.list()) {
			closeLog(tab.content());
		}
	}

	private void attachAgent(SessionTabs.Tab<SessionTab> target) {
		if (agentFactory == null) {
			return;
		}
		SessionTab tab = target.content();
		AgentSession previous = tab.session;
		List<Message> history = previous == null ? List.of() : previous.history();
		// restoreHistory marks any history resumable, so remember whether this one had finished.
		boolean finished = !tab.canResume();
		closeLog(tab);
		tab.log = logFactory.apply(target.id());
		Agent agent = agentFactory.create(
				tab.transcript().approvalHandler(() -> tab.stopRequested),
				event -> onEvent(tab, event)
		);
		tab.permissions = agent.permissions();
		tab.session = agent.session();
		if (!history.isEmpty()) {
			agent.session().restoreHistory(history);
			tab.finished = finished;
		}
	}

	private void submit(SessionTab tab, Runnable run) {
		tab.stopRequested = false;
		tab.finished = false;
		tab.busy.set(true);
		tab.transcript().setActivity(TranscriptStore.ActivityKind.THINKING);
		executor.submit(() -> {
			try {
				if (!tab.closed) {
					UndoHistory.runAs(tab.request, run);
				}
			} catch (RuntimeException e) {
				LOG.log(Level.SEVERE, "Unexpected error in Anvil agent session", e);
				String reason = e.getMessage() == null || e.getMessage().isBlank()
						? e.getClass().getSimpleName()
						: e.getMessage();
				tab.transcript().addError("Something went wrong in Anvil.", reason);
			} finally {
				tab.transcript().endAssistantStream();
				tab.transcript().setActivity(TranscriptStore.ActivityKind.IDLE);
				tab.busy.set(false);
			}
		});
	}

	private void stop(SessionTab tab) {
		boolean running = tab.isRunning();
		// Set before cancelling, so a run that has not started yet still sees it.
		tab.stopRequested = true;
		tab.transcript().cancelPendingApproval();
		if (running) {
			tab.session.stop();
			tab.transcript().setActivity(TranscriptStore.ActivityKind.STOPPING);
		}
	}

	private void onEvent(SessionTab tab, AgentEvent event) {
		AgentSession session = tab.session;
		// AgentSession resets its cancel flag when a run starts, which can swallow an earlier stop().
		if (tab.stopRequested && session != null) {
			session.stop();
		}
		SessionLog log = tab.log;
		if (log != null) {
			log.append(event);
		}

		TranscriptStore transcript = tab.transcript();
		boolean stopping = tab.stopRequested;
		switch (event) {
			case AgentEvent.TurnStart start -> {
				transcript.endAssistantStream();
				setActivity(tab, TranscriptStore.ActivityKind.THINKING, "");
			}
			case AgentEvent.ReasoningDelta delta -> {
				transcript.appendReasoningDelta(delta.delta());
				// A retry goes straight back to the model, so this is what ends its countdown.
				setActivity(tab, TranscriptStore.ActivityKind.THINKING, "");
			}
			case AgentEvent.ReasoningEnd end -> {
				transcript.finishReasoning(end.durationMs());
				setActivity(tab, TranscriptStore.ActivityKind.GENERATING, "");
			}
			case AgentEvent.TextDelta delta -> {
				transcript.appendAssistantDelta(delta.delta());
				setActivity(tab, TranscriptStore.ActivityKind.GENERATING, "");
			}
			case AgentEvent.AssistantText text -> {
				transcript.add(TranscriptStore.EntryKind.ASSISTANT, text.text());
				setActivity(tab, TranscriptStore.ActivityKind.THINKING, "");
			}
			case AgentEvent.ToolCallStart start -> {
				transcript.startTool(start.callId(), start.toolName(), start.arguments());
				setActivity(tab, TranscriptStore.ActivityKind.RUNNING_TOOL, start.toolName());
			}
			case AgentEvent.ToolProgress progress when !progress.message().isBlank() ->
					setActivity(tab, TranscriptStore.ActivityKind.RUNNING_TOOL,
							progress.toolName() + ": " + progress.message());
			case AgentEvent.ToolCallEnd end -> {
				transcript.finishTool(end.callId(), end.toolName(), end.result(), end.durationMs());
				// The next tool call or model step replaces this right away when there is one.
				setActivity(tab, TranscriptStore.ActivityKind.THINKING, "");
			}
			case AgentEvent.RetryScheduled retry -> {
				transcript.discardAssistantStream();
				if (!stopping) {
					transcript.setRetrying(retry.reason(), retry.delayMs(), retry.attempt(), retry.maxAttempts());
				}
			}
			case AgentEvent.CompactionStarted started -> setActivity(tab, TranscriptStore.ActivityKind.COMPACTING, "");
			// Heuristic-only compaction stays silent; opted-in players see which method ran.
			case AgentEvent.CompactionPerformed done when done.method() != AgentEvent.CompactionMethod.HEURISTIC -> {
				transcript.add(TranscriptStore.EntryKind.SYSTEM, done.method() == AgentEvent.CompactionMethod.LLM
						? "Summarized earlier conversation to save context."
						: "Summary unavailable; trimmed earlier conversation instead.");
				setActivity(tab, TranscriptStore.ActivityKind.THINKING, "");
			}
			case AgentEvent.DoomLoopDetected loop ->
					transcript.add(TranscriptStore.EntryKind.SYSTEM, "Breaking repeated loop on " + loop.toolName() + ".");
			case AgentEvent.Error err -> {
				transcript.endAssistantStream();
				transcript.addError(err.message(), err.detail());
			}
			case AgentEvent.TurnEnd end -> {
				transcript.endAssistantStream();
				transcript.setActivity(TranscriptStore.ActivityKind.IDLE);
				switch (end.reason()) {
					case MAX_STEPS -> transcript.add(TranscriptStore.EntryKind.SYSTEM,
							"Paused after " + end.steps() + " steps (the step limit).");
					case CANCELLED -> transcript.add(TranscriptStore.EntryKind.SYSTEM, "Stopped.");
					case COMPLETED, ERROR -> {
					}
				}
			}
			default -> {
			}
		}
		if (session != null) {
			transcript.setEstimatedTokens(session.snapshot().estimatedTokens());
		}
		if (event instanceof AgentEvent.TurnEnd) {
			persist(tab);
		}
	}

	/** Keeps showing "Stopping" once the player pressed Stop, until the run actually ends. */
	private static void setActivity(SessionTab tab, TranscriptStore.ActivityKind kind, String label) {
		if (!tab.stopRequested) {
			tab.transcript().setActivity(kind, label);
		}
	}

	private void persistIdleActiveTab() {
		SessionTab tab = tabs.active().content();
		// Mid-run history can end in unanswered tool calls; TurnEnd saves it once it is consistent.
		if (!tab.isRunning()) {
			persist(tab);
		}
	}

	private void persist(SessionTab tab) {
		synchronized (snapshotLock) {
			int tabId = tabs.list().stream()
					.filter(t -> t.content() == tab)
					.mapToInt(SessionTabs.Tab::id)
					.findFirst()
					.orElse(NO_TAB);
			AgentSession session = tab.session;
			boolean follows = tabId == tabs.activeId() || tabId == snapshotOwner || snapshotOwner == NO_TAB;
			if (tabId == NO_TAB || session == null || !follows) {
				return;
			}
			List<Message> history = session.history();
			if (history.isEmpty()) {
				return;
			}
			try {
				SessionSnapshotStore.save(snapshotPath, history);
				snapshotOwner = tabId;
			} catch (IOException e) {
				LOG.log(Level.WARNING, "Failed to save session snapshot", e);
			}
		}
	}

	private void restoreSnapshot(SessionTabs.Tab<SessionTab> target) {
		SessionTab tab = target.content();
		try {
			synchronized (snapshotLock) {
				List<Message> saved = SessionSnapshotStore.load(snapshotPath);
				if (saved.isEmpty()) {
					return;
				}
				tab.session.restoreHistory(saved);
				snapshotOwner = target.id();
				saved.stream()
						.filter(m -> m.role() == Role.USER && !m.plainText().startsWith("[Compacted"))
						.findFirst()
						.ifPresent(m -> tabs.titleFromPrompt(target.id(), m.plainText()));
				tab.transcript().add(
						TranscriptStore.EntryKind.SYSTEM,
						"Restored previous session (" + saved.size() + " messages)."
				);
			}
		} catch (Exception e) {
			LOG.log(Level.WARNING, "Failed to restore previous session snapshot", e);
		}
	}

	private void deleteSnapshot() {
		synchronized (snapshotLock) {
			snapshotOwner = NO_TAB;
			try {
				SessionSnapshotStore.deleteIfExists(snapshotPath);
			} catch (IOException e) {
				LOG.log(Level.WARNING, "Failed to delete session snapshot", e);
			}
		}
	}

	private static void closeLog(SessionTab tab) {
		SessionLog log = tab.log;
		tab.log = null;
		if (log != null) {
			log.close();
		}
	}
}
