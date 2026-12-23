package dev.anvil.mod.ui;

import com.google.gson.JsonObject;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.ToolResult;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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

	public record Entry(
			long id,
			EntryKind kind,
			String text,
			String detail,
			List<ContentBlock.Image> images
	) {
		public Entry {
			text = text == null ? "" : text;
			detail = detail == null ? "" : detail;
			images = images == null ? List.of() : List.copyOf(images);
		}

		public Entry(long id, EntryKind kind, String text) {
			this(id, kind, text, "", List.of());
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
	private static final int MAX_PREVIEW_CHARS = 120;
	private static final int MAX_ENTRIES = 300;
	private static final int MAX_ARGS_PREVIEW = 180;
	private static final long APPROVAL_TIMEOUT_SECONDS = 120;

	private final Object lock = new Object();
	private final AtomicLong nextId = new AtomicLong(1);
	private final List<Entry> entries = new ArrayList<>();
	private final Set<Long> expandedEntries = new HashSet<>();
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
			evictIfFull();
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
			evictIfFull();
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
		finishTool(toolName, new ToolResult("", isError, false, List.of()), durationMs);
	}

	/**
	 * Updates the most recent matching tool entry with its completion status, duration,
	 * bounded text detail, and image attachments.
	 */
	public void finishTool(String toolName, ToolResult result, long durationMs) {
		if (toolName == null || toolName.isBlank()) {
			return;
		}
		ToolResult safeResult = result == null ? ToolResult.ok("") : result;
		String detail = boundDetail(safeResult.text());
		List<ContentBlock.Image> images = boundImages(safeResult.images());
		String imgBadge = images.isEmpty()
				? ""
				: " [" + images.size() + " img]";
		String updatedText = toolName + " (" + durationMs + "ms) " + (safeResult.isError() ? "✗" : "✓") + imgBadge;
		synchronized (lock) {
			for (int i = entries.size() - 1; i >= 0; i--) {
				Entry e = entries.get(i);
				if (e.kind() == EntryKind.TOOL && e.text().equals(toolName)) {
					entries.set(i, new Entry(e.id(), EntryKind.TOOL, updatedText, detail, images));
					pruneOldImages();
					return;
				}
			}
			evictIfFull();
			entries.add(new Entry(nextId.getAndIncrement(), EntryKind.TOOL, updatedText, detail, images));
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

	public static String previewText(String detail) {
		if (detail == null || detail.isBlank()) {
			return "";
		}
		String singleLine = detail.replaceAll("\\s+", " ").trim();
		if (singleLine.length() <= MAX_PREVIEW_CHARS) {
			return singleLine;
		}
		return singleLine.substring(0, MAX_PREVIEW_CHARS) + "...";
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
				entries.set(i, new Entry(entry.id(), entry.kind(), entry.text(), entry.detail(), List.of()));
			} else {
				List<ContentBlock.Image> kept = imgs.subList(toDrop, imgs.size());
				toDrop = 0;
				entries.set(i, new Entry(entry.id(), entry.kind(), entry.text(), entry.detail(), kept));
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
