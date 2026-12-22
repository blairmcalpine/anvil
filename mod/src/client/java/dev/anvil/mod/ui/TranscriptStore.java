package dev.anvil.mod.ui;

import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe UI transcript and pending-approval state backing {@link AnvilScreen}.
 */
public final class TranscriptStore {

	public enum EntryKind {
		USER,
		ASSISTANT,
		TOOL,
		RETRY,
		ERROR,
		SYSTEM
	}

	public record Entry(long id, EntryKind kind, String text) {}

	public record PendingApproval(
			String toolName,
			PermissionKind kind,
			String argsPreview,
			CompletableFuture<Boolean> decision
	) {
		public void resolve(boolean allowed) {
			decision.complete(allowed);
		}
	}

	private static final int MAX_ENTRIES = 300;
	private static final int MAX_ARGS_PREVIEW = 180;
	private static final long APPROVAL_TIMEOUT_SECONDS = 120;

	private final Object lock = new Object();
	private final AtomicLong nextId = new AtomicLong(1);
	private final List<Entry> entries = new ArrayList<>();
	private boolean streamingAssistant = false;
	private volatile String status = "Idle";
	private volatile int estimatedTokens = 0;
	private final AtomicReference<PendingApproval> pendingApproval = new AtomicReference<>(null);

	public void add(EntryKind kind, String text) {
		if (text == null || text.isBlank()) {
			return;
		}
		synchronized (lock) {
			streamingAssistant = false;
			if (entries.size() >= MAX_ENTRIES) {
				entries.removeFirst();
			}
			entries.add(new Entry(nextId.getAndIncrement(), kind, text));
		}
	}

	/**
	 * Appends a streamed assistant text delta to the active assistant entry (creating one if needed).
	 */
	public void appendAssistantDelta(String delta) {
		if (delta == null || delta.isEmpty()) {
			return;
		}
		synchronized (lock) {
			if (streamingAssistant && !entries.isEmpty() && entries.getLast().kind() == EntryKind.ASSISTANT) {
				Entry last = entries.getLast();
				entries.set(entries.size() - 1, new Entry(last.id(), EntryKind.ASSISTANT, last.text() + delta));
				return;
			}
			if (delta.isBlank()) {
				return;
			}
			if (entries.size() >= MAX_ENTRIES) {
				entries.removeFirst();
			}
			entries.add(new Entry(nextId.getAndIncrement(), EntryKind.ASSISTANT, delta));
			streamingAssistant = true;
		}
	}

	public void endAssistantStream() {
		synchronized (lock) {
			streamingAssistant = false;
		}
	}

	/**
	 * Updates the most recent matching tool entry with its completion status and duration.
	 */
	public void finishTool(String toolName, boolean isError, long durationMs) {
		if (toolName == null || toolName.isBlank()) {
			return;
		}
		String updatedText = toolName + " (" + durationMs + "ms) " + (isError ? "✗" : "✓");
		synchronized (lock) {
			for (int i = entries.size() - 1; i >= 0; i--) {
				Entry e = entries.get(i);
				if (e.kind() == EntryKind.TOOL && e.text().equals(toolName)) {
					entries.set(i, new Entry(e.id(), EntryKind.TOOL, updatedText));
					return;
				}
			}
			entries.add(new Entry(nextId.getAndIncrement(), EntryKind.TOOL, updatedText));
		}
	}

	public List<Entry> snapshotEntries() {
		synchronized (lock) {
			return List.copyOf(entries);
		}
	}

	public void clear() {
		cancelPendingApproval();
		synchronized (lock) {
			streamingAssistant = false;
			entries.clear();
		}
		status = "Idle";
		estimatedTokens = 0;
	}

	public String status() {
		return status;
	}

	public void setStatus(String status) {
		this.status = (status == null || status.isBlank()) ? "Idle" : status;
	}

	public int estimatedTokens() {
		return estimatedTokens;
	}

	public void setEstimatedTokens(int estimatedTokens) {
		this.estimatedTokens = Math.max(0, estimatedTokens);
	}

	public PendingApproval pendingApproval() {
		return pendingApproval.get();
	}

	/**
	 * Blocks the background agent thread until the player clicks Allow/Deny in {@link AnvilScreen},
	 * or until cancelled/stopped/disconnected/timed out.
	 */
	public boolean awaitApproval(PermissionKind kind, String toolName, JsonObject args) {
		String rawArgs = args == null ? "{}" : args.toString();
		String preview = rawArgs.length() > MAX_ARGS_PREVIEW
				? rawArgs.substring(0, MAX_ARGS_PREVIEW) + "..."
				: rawArgs;
		PendingApproval req = new PendingApproval(toolName, kind, preview, new CompletableFuture<>());
		this.pendingApproval.set(req);
		this.status = "Waiting for approval: " + toolName;
		add(EntryKind.SYSTEM, "Approval requested: " + toolName + " (" + kind + ") " + preview);

		try {
			boolean allowed = req.decision().get(APPROVAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
			add(EntryKind.SYSTEM, (allowed ? "Approved " : "Denied ") + toolName + ".");
			return allowed;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		} catch (TimeoutException | ExecutionException e) {
			add(EntryKind.SYSTEM, "Approval timed out for " + toolName + " (denied).");
			return false;
		} finally {
			this.pendingApproval.compareAndSet(req, null);
		}
	}

	public void resolvePendingApproval(boolean allowed) {
		PendingApproval current = this.pendingApproval.get();
		if (current != null) {
			current.resolve(allowed);
		}
	}

	public void cancelPendingApproval() {
		PendingApproval current = this.pendingApproval.get();
		if (current != null) {
			current.resolve(false);
		}
	}
}
