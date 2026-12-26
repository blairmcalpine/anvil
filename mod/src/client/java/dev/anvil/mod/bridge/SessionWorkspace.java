package dev.anvil.mod.bridge;

import dev.anvil.core.agent.AgentEvent;
import dev.anvil.core.agent.AgentSession;
import dev.anvil.core.message.Message;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.permission.PermissionRule;
import dev.anvil.core.session.SavedSession;
import dev.anvil.core.session.SessionDirectory;
import dev.anvil.core.session.SessionHistory;
import dev.anvil.core.session.SessionLog;
import dev.anvil.mod.ui.MessageQueue;
import dev.anvil.mod.ui.Notice;
import dev.anvil.mod.ui.SessionTabs;
import dev.anvil.mod.ui.TranscriptRestore;
import dev.anvil.mod.ui.TranscriptStore;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The open session tabs, their agent runs and their files, with no Minecraft dependencies. Tabs run
 * independently; user actions apply to the active tab.
 *
 * <p>Sessions are global: every open tab follows the player from world to world and comes back after a
 * restart. Each is its own file in one folder, deleted when its tab is closed. All writes run on one
 * background thread, in order.
 *
 * <p>Lock order: this workspace, then a tab. Agent threads never take the workspace lock while holding a
 * tab's.
 */
public final class SessionWorkspace implements AutoCloseable {

	/** A freshly built agent for one tab. */
	public record Agent(AgentSession session, PermissionPolicy permissions) {}

	@FunctionalInterface
	public interface AgentFactory {
		Agent create(PermissionPolicy.ApprovalHandler approvals, Consumer<AgentEvent> listener);
	}

	@FunctionalInterface
	private interface Write {
		void run() throws IOException;
	}

	private static final String LEFT_WORLD_NOTE =
			"The player left that world and may now be in a different one; don't rely on earlier positions or results.";
	private static final Logger LOG = Logger.getLogger(SessionWorkspace.class.getName());

	private final SessionDirectory directory;
	/** Held while undo or redo runs, so a run started meanwhile waits and then hears about it. */
	private final Object revertLock = new Object();
	private final SessionTabs<SessionTab> tabs = new SessionTabs<>(id -> new SessionTab());
	/** The one tab allowed to write each session. A closed tab's session has none. */
	private final Map<String, SessionTab> owners = new ConcurrentHashMap<>();
	private final AtomicInteger threadCount = new AtomicInteger();
	private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "anvil-agent-loop-" + threadCount.incrementAndGet());
		t.setDaemon(true);
		return t;
	});
	private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "anvil-session-io");
		t.setDaemon(true);
		return t;
	});

	private volatile Consumer<Notice> notifier = notice -> {};
	private AgentFactory agentFactory;
	private Function<Path, SessionLog> logFactory;
	/** False at the title screen. */
	private boolean inWorld;

	/**
	 * Brings back the saved tabs before returning.
	 *
	 * @param root the sessions folder
	 */
	public SessionWorkspace(Path root) {
		this.directory = new SessionDirectory(Objects.requireNonNull(root, "root must not be null"));
		restoreTabs();
	}

	/** Called from agent threads when a run finishes, fails or needs approval. */
	public void setNotifier(Consumer<Notice> notifier) {
		this.notifier = Objects.requireNonNull(notifier, "notifier must not be null");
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
	 * Rebuilds every tab's agent, keeping its conversation. Callers must not reconfigure while any tab is
	 * running.
	 *
	 * @param logs opens an event log, and may return {@code null}
	 */
	public synchronized void configure(AgentFactory factory, Function<Path, SessionLog> logs) {
		this.agentFactory = Objects.requireNonNull(factory, "factory must not be null");
		this.logFactory = Objects.requireNonNull(logs, "logs must not be null");
		for (SessionTabs.Tab<SessionTab> tab : tabs.list()) {
			attachAgent(tab);
			openLog(tab.content());
		}
	}

	public synchronized void joinWorld() {
		inWorld = true;
	}

	/** Stops every run and saves. The tabs stay open. */
	public synchronized void leaveWorld() {
		if (!inWorld) {
			return;
		}
		for (SessionTabs.Tab<SessionTab> open : tabs.list()) {
			SessionTab tab = open.content();
			stop(tab);
			if (tab.request != null) {
				addWorldNote(tab, LEFT_WORLD_NOTE);
				tab.request = null;
			}
			persist(tab);
		}
		rememberTabs();
		inWorld = false;
	}

	public synchronized void newTab() {
		attachAgent(tabs.create());
		rememberTabs();
	}

	public synchronized void switchTo(int tabId) {
		if (tabs.activate(tabId)) {
			rememberTabs();
		}
	}

	/** Closes a tab, stops its run and deletes its conversation. */
	public synchronized void closeTab(int tabId) {
		SessionTabs.Tab<SessionTab> removed = tabs.close(tabId).orElse(null);
		if (removed == null) {
			return;
		}
		SessionTab tab = removed.content();
		tab.closed = true;
		stop(tab);
		closeLog(tab);
		String id = tab.sessionId;
		owners.remove(id);
		write(() -> directory.delete(id));
		SessionTabs.Tab<SessionTab> active = tabs.active();
		if (active.content().session == null) {
			attachAgent(active);
		}
		rememberTabs();
	}

	public synchronized void ask(String prompt) {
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
		if (!inWorld) {
			tab.transcript().add(TranscriptStore.EntryKind.SYSTEM, "Join a world to start a conversation.");
			return;
		}
		claim(tab);
		if (tab.title.isEmpty()) {
			tab.title = SessionHistory.title(prompt);
		}
		tabs.titleFromPrompt(target.id(), prompt);
		tab.transcript().add(TranscriptStore.EntryKind.USER, prompt);
		tab.request = new UndoHistory.Request(target.id());
		logPlayerMessage(tab, prompt);
		submit(tab, () -> {
			String note = takeWorldNote(tab);
			session.send(note.isEmpty() ? prompt : note + "\n\n" + prompt);
		});
	}

	public synchronized void resume() {
		SessionTab tab = tabs.active().content();
		AgentSession session = tab.session;
		if (!tab.canResume() || !inWorld) {
			tab.transcript().add(TranscriptStore.EntryKind.SYSTEM, "Nothing to resume.");
			return;
		}
		claim(tab);
		// A restored conversation has none yet. Otherwise this carries on the request already under way.
		if (tab.request == null) {
			tab.request = new UndoHistory.Request(tabs.activeId());
		}
		submit(tab, () -> {
			String note = takeWorldNote(tab);
			if (note.isEmpty()) {
				session.resume();
			} else {
				// Carrying on without saying so would build on blocks that are no longer there.
				session.send(note + "\n\n" + SessionHistory.CONTINUE);
			}
		});
	}

	/** Queues a follow-up on the active tab's run, or starts a run if it is idle. */
	public synchronized void steer(String message) {
		SessionTab tab = tabs.active().content();
		MessageQueue queue = tab.ui().queue();
		// Locked against the end of the run, which would otherwise leave the message in a queue nobody reads.
		synchronized (queue) {
			if (tab.isRunning()) {
				queue.add(message);
				tab.session.steer(message);
				return;
			}
		}
		ask(message);
	}

	/** Takes back a queued message of the active tab, unless the run already has it. */
	public Optional<String> withdraw(long queuedId) {
		SessionTab tab = tabs.active().content();
		return tab.ui().queue().withdraw(queuedId, tab.session::unsteer);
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
					if (tab.content().request != null) {
						addWorldNote(tab.content(), outcome.modelNote());
					}
				}
			}
			return outcome;
		}
	}

	private static void addWorldNote(SessionTab tab, String text) {
		synchronized (tab) {
			tab.worldNote += (tab.worldNote.isEmpty() ? "" : "\n") + SessionHistory.note(text);
		}
	}

	private String takeWorldNote(SessionTab tab) {
		synchronized (revertLock) {
			synchronized (tab) {
				String note = tab.worldNote;
				tab.worldNote = "";
				return note;
			}
		}
	}

	public void stop() {
		stop(tabs.active().content());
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
		leaveWorld();
		executor.shutdownNow();
		awaitTermination(executor);
		synchronized (this) {
			tabs.list().forEach(tab -> persist(tab.content()));
			rememberTabs();
		}
		io.shutdown();
		awaitTermination(io);
		for (SessionTabs.Tab<SessionTab> tab : tabs.list()) {
			closeLog(tab.content());
		}
	}

	private static void awaitTermination(ExecutorService service) {
		try {
			if (!service.awaitTermination(2, TimeUnit.SECONDS)) {
				LOG.warning("Anvil executor did not terminate within 2 seconds");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/** Waits for queued writes, for tests. */
	void flush() {
		CompletableFuture.runAsync(() -> {}, io).join();
	}

	/** Opens a tab for every saved session and selects the one that was active. */
	private void restoreTabs() {
		SessionDirectory.Loaded loaded;
		try {
			loaded = directory.loadAll();
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to restore sessions", e);
			tabs.active().content().transcript().add(TranscriptStore.EntryKind.ERROR,
					"Could not read the saved sessions. The files were left as they are.");
			return;
		}
		SessionTabs.Tab<SessionTab> target = null;
		int active = 0;
		for (SavedSession saved : loaded.sessions()) {
			target = target == null ? tabs.active() : tabs.create();
			show(target, saved);
			if (saved.id().equals(loaded.active())) {
				active = target.id();
			}
		}
		if (target != null) {
			tabs.activate(active != 0 ? active : target.id());
		}
		if (loaded.unreadable() > 0) {
			tabs.active().content().transcript().add(TranscriptStore.EntryKind.ERROR,
					"Could not read " + loaded.unreadable() + " saved session(s). The files were left as they are.");
		}
	}

	/** Puts a saved conversation in a new tab. Its agent and log come later, from {@link #configure}. */
	private void show(SessionTabs.Tab<SessionTab> target, SavedSession saved) {
		SessionTab tab = target.content();
		List<Message> history = SessionHistory.closeOpenToolCalls(saved.messages());
		synchronized (tab) {
			tab.sessionId = saved.id();
			tab.title = saved.title();
			tab.created = saved.created();
			tab.restored = history;
			tab.savedHistory = history;
			tab.savedInterrupted = saved.interrupted();
		}
		owners.put(saved.id(), tab);
		TranscriptRestore.restore(tab.transcript(), history);
		if (saved.interrupted()) {
			tab.transcript().add(TranscriptStore.EntryKind.SYSTEM, "The last run was interrupted.");
		}
		tabs.titleFromPrompt(target.id(), saved.title());
		tab.finished = !saved.interrupted();
	}

	/** Lets a tab write its session, opening its log the first time. */
	private void claim(SessionTab tab) {
		if (owners.put(tab.sessionId, tab) != tab) {
			openLog(tab);
		}
	}

	private void save(SessionTab tab) {
		if (persist(tab)) {
			rememberTabs();
		}
	}

	/** Queues the tab's conversation for writing if it changed. Returns whether this was its first save. */
	private boolean persist(SessionTab tab) {
		synchronized (tab) {
			if (owners.get(tab.sessionId) != tab) {
				return false;
			}
			// A run in progress can end in unanswered tool calls, which providers would reject on resume.
			List<Message> history = SessionHistory.closeOpenToolCalls(tab.history());
			// A note the model has not heard yet, in case the game closes before writing again.
			String note = tab.worldNote;
			if (!note.isEmpty() && !history.isEmpty()) {
				history = new ArrayList<>(history);
				history.add(Message.user(note));
			}
			boolean interrupted = !tab.finished;
			if (history.isEmpty() || (history.equals(tab.savedHistory) && interrupted == tab.savedInterrupted)) {
				return false;
			}
			boolean first = tab.savedHistory == null;
			tab.savedHistory = history;
			tab.savedInterrupted = interrupted;
			SavedSession saved = new SavedSession(
					tab.sessionId, tab.title, tab.created, Instant.now(), interrupted, history);
			write(() -> {
				if (owners.get(saved.id()) != tab) {
					return;
				}
				try {
					directory.save(saved);
				} catch (IOException e) {
					synchronized (tab) {
						tab.savedHistory = null;
					}
					tab.transcript().add(TranscriptStore.EntryKind.ERROR, "Could not save this conversation: " + e.getMessage());
					throw e;
				}
			});
			return first;
		}
	}

	/** Records which conversations are open and which one is active. */
	private synchronized void rememberTabs() {
		List<String> ids = new ArrayList<>();
		String active = "";
		for (SessionTabs.Tab<SessionTab> open : tabs.list()) {
			SessionTab tab = open.content();
			synchronized (tab) {
				if (tab.savedHistory == null) {
					continue;
				}
				ids.add(tab.sessionId);
				if (open.id() == tabs.activeId()) {
					active = tab.sessionId;
				}
			}
		}
		SessionDirectory.OpenTabs openTabs = new SessionDirectory.OpenTabs(List.copyOf(ids), active);
		write(() -> directory.saveOpenTabs(openTabs));
	}

	private void write(Write task) {
		try {
			io.execute(() -> {
				try {
					task.run();
				} catch (IOException | RuntimeException e) {
					LOG.log(Level.WARNING, "Session file operation failed", e);
				}
			});
		} catch (RejectedExecutionException e) {
			LOG.log(Level.WARNING, "Session file operation dropped during shutdown", e);
		}
	}

	private void logPlayerMessage(SessionTab tab, String message) {
		SessionLog log = tab.log;
		if (log != null) {
			write(() -> log.userMessage(message));
		}
	}

	private void openLog(SessionTab tab) {
		closeLog(tab);
		if (logFactory != null && owners.get(tab.sessionId) == tab) {
			tab.log = logFactory.apply(directory.logPath(tab.sessionId));
		}
	}

	private void attachAgent(SessionTabs.Tab<SessionTab> target) {
		if (agentFactory == null) {
			return;
		}
		SessionTab tab = target.content();
		AgentSession previous = tab.session;
		List<Message> history = tab.history();
		// restoreHistory marks any history resumable, so remember whether this one had finished.
		boolean finished = previous == null ? tab.finished : !tab.canResume();
		Agent agent = agentFactory.create(
				tab.transcript().approvalHandler(
						() -> tab.stopRequested, toolName -> notify(tab, Notice.Kind.NEEDS_APPROVAL, toolName)),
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
				if (!tab.closed && !tab.stopRequested) {
					UndoHistory.runAs(tab.request, run);
				}
			} catch (RuntimeException e) {
				LOG.log(Level.SEVERE, "Unexpected error in Anvil agent session", e);
				String reason = e.getMessage() == null || e.getMessage().isBlank()
						? e.getClass().getSimpleName()
						: e.getMessage();
				tab.transcript().addError("Something went wrong in Anvil.", reason);
				notify(tab, Notice.Kind.FAILED, "");
			} finally {
				tab.transcript().endAssistantStream();
				tab.transcript().setActivity(TranscriptStore.ActivityKind.IDLE);
				save(tab);
				MessageQueue queue = tab.ui().queue();
				synchronized (queue) {
					AgentSession session = tab.session;
					queue.reclaimAll(text -> session != null && session.unsteer(text));
					tab.busy.set(false);
				}
			}
		});
	}

	private void stop(SessionTab tab) {
		boolean running = tab.isRunning();
		// Set before cancelling, so a run that has not started yet still sees it.
		tab.stopRequested = true;
		tab.transcript().cancelPendingApproval();
		if (running) {
			tab.ui().queue().reclaim(tab.session::unsteer);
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
			write(() -> {
				// An event that arrives as the tab closes must not recreate the deleted log.
				if (!tab.closed) {
					log.append(event);
				}
			});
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
			case AgentEvent.SteerDelivered steer -> {
				tab.ui().queue().delivered(steer.message());
				transcript.add(TranscriptStore.EntryKind.USER, steer.message());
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
					case MAX_STEPS -> {
						transcript.add(TranscriptStore.EntryKind.SYSTEM,
								"Paused after " + end.steps() + " steps (the step limit).");
						notify(tab, Notice.Kind.PAUSED, "");
					}
					case CANCELLED -> transcript.add(TranscriptStore.EntryKind.SYSTEM, "Stopped.");
					case COMPLETED -> notify(tab, Notice.Kind.FINISHED, "");
					case ERROR -> notify(tab, Notice.Kind.FAILED, "");
				}
			}
			case AgentEvent.RetryStarted started -> {
				if (!stopping) {
					transcript.setAwaitingRetry(started.attempt(), started.maxAttempts());
				}
			}
			case AgentEvent.ModelActivity activity -> setActivity(tab, switch (activity.phase()) {
				case REASONING -> TranscriptStore.ActivityKind.THINKING;
				case TOOL_CALL -> TranscriptStore.ActivityKind.PREPARING_TOOL;
			}, "");
			default -> {
			}
		}
		if (session != null) {
			transcript.setEstimatedTokens(session.snapshot().estimatedTokens());
		}
		if (event instanceof AgentEvent.TurnEnd end) {
			tab.finished = end.reason() == AgentEvent.StopReason.COMPLETED;
		}
		// The points where the history has just changed, so a crash loses at most the step in progress.
		switch (event) {
			case AgentEvent.TurnStart e -> save(tab);
			case AgentEvent.ToolCallStart e -> save(tab);
			case AgentEvent.ToolCallEnd e -> save(tab);
			case AgentEvent.CompactionStarted e -> save(tab);
			case AgentEvent.TurnEnd e -> save(tab);
			default -> {
			}
		}
	}

	private void notify(SessionTab tab, Notice.Kind kind, String subject) {
		if (tab.stopRequested || tab.closed) {
			return;
		}
		tabs.list().stream()
				.filter(t -> t.content() == tab)
				.findFirst()
				.ifPresent(t -> notifier.accept(new Notice(t.id(), t.title(), kind, subject)));
	}

	/** Keeps showing "Stopping" once the player pressed Stop, until the run actually ends. */
	private static void setActivity(SessionTab tab, TranscriptStore.ActivityKind kind, String label) {
		if (!tab.stopRequested) {
			tab.transcript().setActivity(kind, label);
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
