package dev.anvil.mod.bridge;

import dev.anvil.core.agent.AgentSession;
import dev.anvil.core.message.Message;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.session.SessionDirectory;
import dev.anvil.core.session.SessionLog;
import dev.anvil.mod.ui.TabUiState;
import dev.anvil.mod.ui.TranscriptStore;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Everything one session tab owns. Agent events and permission prompts are bound to the tab that
 * started the run, so they reach its transcript and its file no matter which tab or world is on screen.
 */
public final class SessionTab {

	private final TranscriptStore transcript = new TranscriptStore();
	private final TabUiState ui = new TabUiState();
	/** True from the moment a run is submitted until its worker finishes. */
	final AtomicBoolean busy = new AtomicBoolean(false);

	volatile AgentSession session;
	volatile PermissionPolicy permissions;
	volatile SessionLog log;
	volatile boolean stopRequested;
	/** Set when the conversation completed, so it must not be offered for resume. */
	volatile boolean finished;
	volatile boolean closed;
	/** The player request whose world edits undo treats as one. */
	volatile UndoHistory.Request request;
	/** What the model has not yet been told about undo or redo. */
	volatile String worldNote = "";

	volatile String sessionId;
	volatile String title;
	volatile Instant created;
	/** Where this conversation is saved: fixed once it has one, so it cannot follow the player elsewhere. */
	volatile SessionDirectory home;
	/** Opened from the pre-world folder and not yet continued, so not yet part of any world. */
	volatile boolean older;
	/** The folder to remove the file from once it has been saved under {@link #home}. */
	volatile SessionDirectory adoptedFrom;
	/** History loaded from disk, until an agent exists to hold it. */
	volatile List<Message> restored;
	/** What was last queued for writing. Guarded by this tab. */
	List<Message> savedHistory;
	boolean savedInterrupted;

	SessionTab() {
		startFresh();
	}

	/** Makes this tab a new, empty conversation. Whatever was saved before stays on disk. */
	synchronized void startFresh() {
		sessionId = UUID.randomUUID().toString();
		title = "";
		created = Instant.now();
		home = null;
		older = false;
		adoptedFrom = null;
		restored = List.of();
		savedHistory = null;
		savedInterrupted = false;
		finished = false;
		worldNote = "";
	}

	public TranscriptStore transcript() {
		return transcript;
	}

	List<Message> history() {
		AgentSession current = session;
		return current != null ? current.history() : restored;
	}

	boolean isBlank() {
		return !isRunning() && title.isEmpty() && history().isEmpty();
	}

	public TabUiState ui() {
		return ui;
	}

	public boolean isRunning() {
		AgentSession current = session;
		return busy.get() || (current != null && current.isRunning());
	}

	public boolean canResume() {
		AgentSession current = session;
		return !busy.get() && !finished && current != null && current.canResume();
	}
}
