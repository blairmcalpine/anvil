package dev.anvil.mod.ui;

import com.google.gson.JsonObject;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.ToolResult;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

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

	public enum ToolStatus {
		RUNNING,
		OK,
		ERROR
	}

	/** Call metadata carried by {@link EntryKind#TOOL} entries. */
	public record ToolCall(String callId, String args, ToolStatus status, long durationMs) {}

	/**
	 * One transcript line. For tool entries, {@code text} is the tool name, {@code detail} the bounded
	 * result text, and {@code tool} is non-null.
	 */
	public record Entry(
			long id,
			EntryKind kind,
			String text,
			String detail,
			List<ContentBlock.Image> images,
			ToolCall tool
	) {
		public Entry {
			text = text == null ? "" : text;
			detail = detail == null ? "" : detail;
			images = images == null ? List.of() : List.copyOf(images);
		}

		public Entry(long id, EntryKind kind, String text) {
			this(id, kind, text, "", List.of(), null);
		}

		private Entry withImages(List<ContentBlock.Image> newImages) {
			return new Entry(id, kind, text, detail, newImages, tool);
		}
	}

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

	public static final int MAX_DETAIL_CHARS = 2_000;
	public static final int MAX_RETAINED_IMAGES = 12;
	private static final int MAX_TOOL_ARGS_CHARS = 1_000;
	private static final int MAX_ENTRIES = 300;
	private static final int MAX_ARGS_PREVIEW = 180;
	private static final long APPROVAL_TIMEOUT_SECONDS = 120;

	/** Shared by all stores so entry ids, which key cached textures, stay unique across session tabs. */
	private static final AtomicLong NEXT_ID = new AtomicLong(1);

	private final Object lock = new Object();
	private final List<Entry> entries = new ArrayList<>();
	private final Set<Long> expandedEntries = new HashSet<>();
	private boolean streamingAssistant = false;
	private volatile String status = "Idle";
	private volatile int estimatedTokens = 0;
	private final AtomicReference<PendingApproval> pendingApproval = new AtomicReference<>(null);

	/**
	 * Appends a text entry. Tool entries carry call metadata and must go through {@link #startTool}.
	 */
	public void add(EntryKind kind, String text) {
		if (kind == EntryKind.TOOL) {
			throw new IllegalArgumentException("Use startTool/finishTool for tool entries");
		}
		if (text == null || text.isBlank()) {
			return;
		}
		synchronized (lock) {
			streamingAssistant = false;
			evictIfFull();
			entries.add(new Entry(NEXT_ID.getAndIncrement(), kind, text));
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
			evictIfFull();
			entries.add(new Entry(NEXT_ID.getAndIncrement(), EntryKind.ASSISTANT, delta));
			streamingAssistant = true;
		}
	}

	public void endAssistantStream() {
		synchronized (lock) {
			streamingAssistant = false;
		}
	}

	/**
	 * Appends a tool entry in the {@link ToolStatus#RUNNING} state.
	 */
	public void startTool(String callId, String toolName, JsonObject args) {
		if (toolName == null || toolName.isBlank()) {
			return;
		}
		ToolCall call = new ToolCall(callId, boundArgs(args), ToolStatus.RUNNING, 0);
		synchronized (lock) {
			streamingAssistant = false;
			evictIfFull();
			entries.add(new Entry(NEXT_ID.getAndIncrement(), EntryKind.TOOL, toolName, "", List.of(), call));
		}
	}

	/**
	 * Completes the matching running tool entry with its status, duration, bounded text detail, and
	 * image attachments. The entry keeps its id, so its expanded state survives completion.
	 */
	public void finishTool(String callId, String toolName, ToolResult result, long durationMs) {
		if (toolName == null || toolName.isBlank()) {
			return;
		}
		ToolResult safeResult = result == null ? ToolResult.ok("") : result;
		String detail = boundDetail(safeResult.text());
		List<ContentBlock.Image> images = boundImages(safeResult.images());
		ToolStatus finished = safeResult.isError() ? ToolStatus.ERROR : ToolStatus.OK;
		synchronized (lock) {
			for (int i = entries.size() - 1; i >= 0; i--) {
				Entry e = entries.get(i);
				if (e.tool() != null
						&& e.tool().status() == ToolStatus.RUNNING
						&& e.text().equals(toolName)
						&& Objects.equals(e.tool().callId(), callId)) {
					ToolCall call = new ToolCall(callId, e.tool().args(), finished, durationMs);
					entries.set(i, new Entry(e.id(), EntryKind.TOOL, toolName, detail, images, call));
					pruneOldImages();
					return;
				}
			}
			evictIfFull();
			ToolCall call = new ToolCall(callId, "", finished, durationMs);
			entries.add(new Entry(NEXT_ID.getAndIncrement(), EntryKind.TOOL, toolName, detail, images, call));
			pruneOldImages();
		}
	}

	public boolean isExpanded(long entryId) {
		synchronized (lock) {
			return expandedEntries.contains(entryId);
		}
	}

	public boolean toggleExpanded(long entryId) {
		synchronized (lock) {
			if (expandedEntries.contains(entryId)) {
				expandedEntries.remove(entryId);
				return false;
			}
			expandedEntries.add(entryId);
			return true;
		}
	}

	public Set<Long> snapshotExpanded() {
		synchronized (lock) {
			return Set.copyOf(expandedEntries);
		}
	}

	private static String boundArgs(JsonObject args) {
		if (args == null || args.isEmpty()) {
			return "";
		}
		String raw = args.toString();
		if (raw.length() <= MAX_TOOL_ARGS_CHARS) {
			return raw;
		}
		return raw.substring(0, MAX_TOOL_ARGS_CHARS) + "... [truncated]";
	}

	private static String boundDetail(String raw) {
		if (raw == null || raw.isBlank()) {
			return "";
		}
		String trimmed = raw.trim();
		if (trimmed.length() <= MAX_DETAIL_CHARS) {
			return trimmed;
		}
		return trimmed.substring(0, MAX_DETAIL_CHARS) + "\n... [truncated]";
	}

	private static List<ContentBlock.Image> boundImages(List<ContentBlock.Image> raw) {
		if (raw == null || raw.isEmpty()) {
			return List.of();
		}
		if (raw.size() <= MAX_RETAINED_IMAGES) {
			return List.copyOf(raw);
		}
		return List.copyOf(raw.subList(raw.size() - MAX_RETAINED_IMAGES, raw.size()));
	}

	private void evictIfFull() {
		if (entries.size() >= MAX_ENTRIES) {
			Entry removed = entries.removeFirst();
			expandedEntries.remove(removed.id());
		}
	}

	private void pruneOldImages() {
		int total = 0;
		for (Entry entry : entries) {
			total += entry.images().size();
		}
		int toDrop = total - MAX_RETAINED_IMAGES;
		if (toDrop <= 0) {
			return;
		}
		for (int i = 0; i < entries.size() && toDrop > 0; i++) {
			Entry entry = entries.get(i);
			List<ContentBlock.Image> imgs = entry.images();
			if (imgs.isEmpty()) {
				continue;
			}
			if (imgs.size() <= toDrop) {
				toDrop -= imgs.size();
				entries.set(i, entry.withImages(List.of()));
			} else {
				List<ContentBlock.Image> kept = imgs.subList(toDrop, imgs.size());
				toDrop = 0;
				entries.set(i, entry.withImages(kept));
			}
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
			expandedEntries.clear();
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
	 *
	 * @param cancelled whether the run has been stopped. A stop sets this before calling
	 *     {@link #cancelPendingApproval}, so one that ran before the request was published is seen here.
	 */
	public boolean awaitApproval(PermissionKind kind, String toolName, JsonObject args, BooleanSupplier cancelled) {
		String rawArgs = args == null ? "{}" : args.toString();
		String preview = rawArgs.length() > MAX_ARGS_PREVIEW
				? rawArgs.substring(0, MAX_ARGS_PREVIEW) + "..."
				: rawArgs;
		PendingApproval req = new PendingApproval(toolName, kind, preview, new CompletableFuture<>());
		this.pendingApproval.set(req);
		// Check only after publishing: checking first would let a stop slip in between and orphan the request.
		if (cancelled.getAsBoolean()) {
			req.resolve(false);
			this.pendingApproval.compareAndSet(req, null);
			return false;
		}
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

	public void cancelPendingApproval() {
		PendingApproval current = this.pendingApproval.get();
		if (current != null) {
			current.resolve(false);
		}
	}
}
