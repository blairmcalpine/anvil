package dev.anvil.mod.bridge;

import dev.anvil.core.agent.AgentSession;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.session.SessionLog;
import dev.anvil.mod.ui.TranscriptStore;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Everything one session tab owns. Agent events and permission prompts are bound to the tab that
 * started the run, so they reach its transcript no matter which tab is on screen.
 */
public final class SessionTab {

	private final TranscriptStore transcript = new TranscriptStore();
	/** True from the moment a run is submitted until its worker finishes. */
	final AtomicBoolean busy = new AtomicBoolean(false);

	volatile AgentSession session;
	volatile PermissionPolicy permissions;
	volatile SessionLog log;
	volatile boolean stopRequested;
	/** Set when a rebuilt session holds a completed conversation, which must not be offered for resume. */
	volatile boolean finished;
	volatile boolean closed;
	/** The player request whose world edits undo treats as one. */
	volatile UndoHistory.Request request;
	/** What the model has not yet been told about undo or redo. */
	volatile String worldNote = "";

	SessionTab() {}

	public TranscriptStore transcript() {
		return transcript;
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
