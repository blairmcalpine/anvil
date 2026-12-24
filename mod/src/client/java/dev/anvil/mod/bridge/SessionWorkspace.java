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
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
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
import java.util.stream.Collectors;

/**
 * The open session tabs, their agent runs and their files, with no Minecraft dependencies. Tabs run
 * independently; user actions apply to the active tab.
 *
 * <p>Conversations belong to a world. Each one is its own file under {@code worlds/<world>/}, and a tab
 * keeps writing to that file even after the player moves on, so a late event cannot cross worlds. All file
 * I/O runs on one background thread, in order.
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

	/** @param older saved before conversations belonged to a world, so its world is unknown */
	public record SavedEntry(String id, String title, Instant updated, int messageCount, boolean older) {}

	/** @param unreadable damaged files, which are left as they are */
	public record Listing(List<SavedEntry> sessions, int unreadable) {}

	private record World(WorldId id, SessionDirectory directory) {}

	private record Loaded(List<SavedSession> sessions, String active, int unreadable) {}

	@FunctionalInterface
	private interface Write {
		void run() throws IOException;
	}

	static final int MAX_SESSIONS_PER_WORLD = 50;
	private static final Logger LOG = Logger.getLogger(SessionWorkspace.class.getName());

	private final Path root;
	private final SessionDirectory olderSessions;
	private final Executor clientThread;
	/** Held while undo or redo runs, so a run started meanwhile waits and then hears about it. */
	private final Object revertLock = new Object();
	private final SessionTabs<SessionTab> tabs = new SessionTabs<>(id -> new SessionTab());
	/** The one tab allowed to write each session. A reopened or deleted session silences earlier ones. */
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
	/** Null at the title screen. */
	private World world;
	/** True until the joined world's open tabs are back, so they are not forgotten in the meantime. */
	private boolean loading;

	/**
	 * @param root the sessions folder
	 * @param clientThread where loaded conversations are put on screen
	 */
	public SessionWorkspace(Path root, Executor clientThread) {
		this.root = Objects.requireNonNull(root, "root must not be null");
		this.clientThread = Objects.requireNonNull(clientThread, "clientThread must not be null");
		this.olderSessions = new SessionDirectory(root.resolve("older"));
		// The single snapshot of earlier versions. Its world is unknown, so it is kept apart from all of them.
		write(() -> olderSessions.adopt(root.resolve("latest-session.json")));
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

	/** Brings back the tabs that were open in this world. Rejoining the current world changes nothing. */
	public synchronized CompletableFuture<Void> joinWorld(WorldId id) {
		Objects.requireNonNull(id, "id must not be null");
		if (world != null && world.id().equals(id)) {
			return CompletableFuture.completedFuture(null);
		}
		leaveWorld();
		World joined = new World(id, new SessionDirectory(root.resolve("worlds").resolve(id.directoryName())));
		world = joined;
		loading = true;
		return CompletableFuture.supplyAsync(() -> loadOpenTabs(joined.directory()), io)
				.thenAcceptAsync(loaded -> showLoaded(joined, loaded), clientThread);
	}

	/** Stops every run, saves, and clears the screen for the next world. */
	public synchronized void leaveWorld() {
		if (world == null) {
			return;
		}
		for (SessionTabs.Tab<SessionTab> tab : tabs.list()) {
			// Closed first, so a run still waiting for a thread never starts.
			tab.content().closed = true;
			stop(tab.content());
			persist(tab.content());
		}
		rememberTabs();
		world = null;
		loading = false;
		tabs.reset();
		attachAgent(tabs.active());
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

	/** Closes a tab and stops its run. The conversation stays in the session list. */
	public synchronized void closeTab(int tabId) {
		SessionTabs.Tab<SessionTab> removed = tabs.close(tabId).orElse(null);
		if (removed == null) {
			return;
		}
		SessionTab tab = removed.content();
		tab.closed = true;
		stop(tab);
		persist(tab);
		SessionTabs.Tab<SessionTab> active = tabs.active();
		if (active.content().session == null) {
			attachAgent(active);
		}
		rememberTabs();
	}

	/** This world's saved conversations, plus any from before they were kept per world. Newest first. */
	public synchronized CompletableFuture<Listing> list() {
		if (world == null) {
			return CompletableFuture.completedFuture(new Listing(List.of(), 0));
		}
		SessionDirectory directory = world.directory();
		return CompletableFuture.supplyAsync(() -> {
			try {
				SessionDirectory.Listing here = directory.list();
				SessionDirectory.Listing older = olderSessions.list();
				List<SavedEntry> all = new ArrayList<>();
				here.sessions().forEach(s -> all.add(entry(s, false)));
				older.sessions().forEach(s -> all.add(entry(s, true)));
				all.sort(Comparator.comparing(SavedEntry::updated).reversed());
				return new Listing(List.copyOf(all), here.unreadable() + older.unreadable());
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}, io);
	}

	public synchronized Set<String> openSessionIds() {
		return tabs.list().stream().map(tab -> tab.content().sessionId).collect(Collectors.toSet());
	}

	/** Shows a saved conversation, switching to its tab if it already has one. */
	public synchronized CompletableFuture<Void> open(String id, boolean older) {
		if (world == null || activateSession(id)) {
			return CompletableFuture.completedFuture(null);
		}
		World current = world;
		SessionDirectory directory = older ? olderSessions : current.directory();
		return CompletableFuture.supplyAsync(() -> {
			try {
				return directory.load(id);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}, io).handleAsync((saved, error) -> {
			synchronized (this) {
				if (world != current) {
					return null;
				}
				if (error != null) {
					LOG.log(Level.WARNING, "Failed to open session " + id, error);
					tabs.active().content().transcript().add(
							TranscriptStore.EntryKind.ERROR, "Could not read that session. The file was left as is.");
				} else if (!activateSession(id)) {
					tabs.activate(show(saved, directory, older));
					rememberTabs();
				}
				return null;
			}
		}, clientThread);
	}

	/** Deletes a saved conversation, closing its tab if it has one. */
	public synchronized CompletableFuture<Void> delete(String id, boolean older) {
		if (world == null) {
			return CompletableFuture.completedFuture(null);
		}
		SessionDirectory directory = older ? olderSessions : world.directory();
		for (SessionTabs.Tab<SessionTab> open : tabs.list()) {
			SessionTab tab = open.content();
			if (tab.sessionId.equals(id)) {
				tab.home = null;
				closeLog(tab);
				closeTab(open.id());
			}
		}
		owners.remove(id);
		return CompletableFuture.runAsync(() -> {
			try {
				directory.delete(id);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}, io);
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
		if (world == null) {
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
		if (!tab.canResume() || world == null) {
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
					SessionTab content = tab.content();
					AgentSession session = content.session;
					if (session != null && !session.history().isEmpty()) {
						content.worldNote += (content.worldNote.isEmpty() ? "" : "\n") + SessionHistory.note(outcome.modelNote());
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

	/** Starts a fresh conversation in the active tab. The old one stays in the session list. */
	public synchronized void clearActive() {
		SessionTabs.Tab<SessionTab> target = tabs.active();
		SessionTab tab = target.content();
		if (tab.isRunning()) {
			tab.transcript().add(TranscriptStore.EntryKind.SYSTEM, "Cannot clear while running. Press Stop first.");
			return;
		}
		persist(tab);
		closeLog(tab);
		tab.startFresh();
		if (tab.session != null) {
			tab.session.clear();
		}
		tab.transcript().clear();
		tabs.resetTitle(target.id());
		rememberTabs();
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

	private Loaded loadOpenTabs(SessionDirectory directory) {
		SessionDirectory.OpenTabs open = directory.openTabs();
		List<SavedSession> sessions = new ArrayList<>();
		int unreadable = 0;
		for (String id : open.ids()) {
			if (!directory.contains(id)) {
				continue;
			}
			try {
				sessions.add(directory.load(id));
			} catch (IOException e) {
				LOG.log(Level.WARNING, "Failed to restore session " + id, e);
				unreadable++;
			}
		}
		return new Loaded(sessions, open.active(), unreadable);
	}

	private synchronized void showLoaded(World joined, Loaded loaded) {
		if (world != joined) {
			return;
		}
		SessionTabs.Tab<SessionTab> before = tabs.active();
		// If the player already started typing into a tab while this loaded, do not pull them away from it.
		boolean untouched = tabs.list().size() == 1 && before.content().isBlank();
		int restoredActive = 0;
		int last = 0;
		for (SavedSession saved : loaded.sessions()) {
			last = show(saved, joined.directory(), false);
			if (saved.id().equals(loaded.active())) {
				restoredActive = last;
			}
		}
		int activate = !untouched || last == 0 ? before.id() : restoredActive != 0 ? restoredActive : last;
		tabs.activate(activate);
		loading = false;
		if (loaded.unreadable() > 0) {
			tabs.active().content().transcript().add(TranscriptStore.EntryKind.ERROR,
					"Could not read " + loaded.unreadable() + " saved session(s). The files were left as they are.");
		}
		rememberTabs();
	}

	/** Puts a saved conversation in the active tab if that is blank, else in a new one. Returns the tab id. */
	private int show(SavedSession saved, SessionDirectory directory, boolean older) {
		SessionTabs.Tab<SessionTab> target = tabs.active();
		if (!target.content().isBlank()) {
			target = tabs.create();
			attachAgent(target);
		}
		SessionTab tab = target.content();
		List<Message> history = SessionHistory.closeOpenToolCalls(saved.messages());
		closeLog(tab);
		synchronized (tab) {
			tab.startFresh();
			tab.sessionId = saved.id();
			tab.title = saved.title();
			tab.created = saved.created();
			tab.home = directory;
			tab.older = older;
			tab.restored = history;
			tab.savedHistory = history;
			tab.savedInterrupted = saved.interrupted();
		}
		owners.put(saved.id(), tab);
		tab.transcript().clear();
		TranscriptRestore.restore(tab.transcript(), history);
		if (saved.interrupted()) {
			tab.transcript().add(TranscriptStore.EntryKind.SYSTEM, "The last run was interrupted.");
		}
		tabs.titleFromPrompt(target.id(), saved.title());
		if (tab.session != null) {
			tab.session.restoreHistory(history);
		}
		// Set after restoreHistory, which treats any history as resumable.
		tab.finished = !saved.interrupted();
		openLog(tab);
		return target.id();
	}

	private boolean activateSession(String id) {
		for (SessionTabs.Tab<SessionTab> tab : tabs.list()) {
			if (tab.content().sessionId.equals(id)) {
				tabs.activate(tab.id());
				rememberTabs();
				return true;
			}
		}
		return false;
	}

	/** Gives a tab its file in the current world, moving an older conversation there once it is continued. */
	private void claim(SessionTab tab) {
		synchronized (tab) {
			if (tab.home == null || tab.older) {
				tab.adoptedFrom = tab.older ? tab.home : null;
				tab.older = false;
				tab.savedHistory = null;
				tab.home = world.directory();
				openLog(tab);
			}
		}
		owners.put(tab.sessionId, tab);
	}

	private void save(SessionTab tab) {
		if (persist(tab)) {
			rememberTabs();
		}
	}

	/** Queues the tab's conversation for writing if it changed. Returns whether this was its first save. */
	private boolean persist(SessionTab tab) {
		synchronized (tab) {
			SessionDirectory home = tab.home;
			if (home == null || tab.older) {
				return false;
			}
			// A run in progress can end in unanswered tool calls, which providers would reject on resume.
			List<Message> history = SessionHistory.closeOpenToolCalls(tab.history());
			// An undo the model has not heard about yet, in case the player leaves before writing again.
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
			SessionDirectory adoptedFrom = tab.adoptedFrom;
			write(() -> {
				if (owners.get(saved.id()) != tab) {
					return;
				}
				try {
					home.save(saved);
				} catch (IOException e) {
					synchronized (tab) {
						tab.savedHistory = null;
					}
					tab.transcript().add(TranscriptStore.EntryKind.ERROR, "Could not save this conversation: " + e.getMessage());
					throw e;
				}
				if (adoptedFrom != null) {
					adoptedFrom.delete(saved.id());
				}
			});
			return first;
		}
	}

	/** Records which conversations are open here, and prunes the oldest closed ones. */
	private synchronized void rememberTabs() {
		if (world == null || loading) {
			return;
		}
		SessionDirectory directory = world.directory();
		Set<String> ids = new LinkedHashSet<>();
		String active = "";
		for (SessionTabs.Tab<SessionTab> open : tabs.list()) {
			SessionTab tab = open.content();
			synchronized (tab) {
				if (tab.older || tab.savedHistory == null || !directory.equals(tab.home)) {
					continue;
				}
				ids.add(tab.sessionId);
				if (open.id() == tabs.activeId()) {
					active = tab.sessionId;
				}
			}
		}
		SessionDirectory.OpenTabs openTabs = new SessionDirectory.OpenTabs(List.copyOf(ids), active);
		write(() -> {
			directory.saveOpenTabs(openTabs);
			directory.prune(MAX_SESSIONS_PER_WORLD, ids);
		});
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

	private static SavedEntry entry(SessionDirectory.Summary s, boolean older) {
		return new SavedEntry(s.id(), s.title(), s.updated(), s.messageCount(), older);
	}

	private void logPlayerMessage(SessionTab tab, String message) {
		SessionLog log = tab.log;
		if (log != null) {
			write(() -> log.userMessage(message));
		}
	}

	private void openLog(SessionTab tab) {
		closeLog(tab);
		SessionDirectory home = tab.home;
		if (logFactory != null && home != null && !tab.older) {
			tab.log = logFactory.apply(home.logPath(tab.sessionId));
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
				if (!tab.closed) {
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
			write(() -> log.append(event));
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
