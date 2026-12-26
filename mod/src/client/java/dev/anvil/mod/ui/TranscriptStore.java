package dev.anvil.mod.ui;

import com.google.gson.JsonObject;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.permission.PermissionRule;
import dev.anvil.core.tool.ToolResult;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Thread-safe UI transcript and pending-approval state backing {@link AnvilScreen}.
 */
public final class TranscriptStore {

	public enum EntryKind {
		USER,
		ASSISTANT,
		/** {@code detail} is the reasoning text, if the provider shared any. */
		REASONING,
		TOOL,
		/** {@code text} is the plain-language message; {@code detail} the technical cause, shown on expand. */
		ERROR,
		SYSTEM
	}

	/** What the agent is doing right now, shown as the live row at the bottom of the transcript. */
	public enum ActivityKind {
		IDLE,
		THINKING,
		GENERATING,
		RUNNING_TOOL,
		WAITING_APPROVAL,
		RETRYING,
		/** A retry was sent and the model has not answered yet. */
		AWAITING_RETRY,
		/** The model is writing a tool call, which streams nothing visible. */
		PREPARING_TOOL,
		COMPACTING,
		STOPPING
	}

	/**
	 * @param label tool name, tool progress, or retry reason, depending on {@code kind}
	 * @param sinceMs when this activity began, for the elapsed timer
	 * @param retryAtMs when the pending retry fires; only meaningful for {@link ActivityKind#RETRYING}
	 */
	public record Activity(ActivityKind kind, String label, long sinceMs, long retryAtMs, int attempt, int maxAttempts) {
		public static final Activity IDLE = new Activity(ActivityKind.IDLE, "", 0, 0, 0, 0);

		public Activity {
			Objects.requireNonNull(kind, "kind must not be null");
			label = label == null ? "" : label;
		}

		public boolean isIdle() {
			return kind == ActivityKind.IDLE;
		}
	}

	public enum ToolStatus {
		RUNNING,
		OK,
		ERROR
	}

	/** Call metadata carried by {@link EntryKind#TOOL} entries. */
	public record ToolCall(String callId, String args, ToolStatus status, long durationMs, String summary) {
		public ToolCall(String callId, String args, ToolStatus status, long durationMs) {
			this(callId, args, status, durationMs, "");
		}
	}

	/** {@link Entry#thoughtMs} of reasoning that is still streaming. */
	public static final long STILL_THINKING = -1;
	/** Duration of reasoning or a tool call restored from a saved session, which does not record it. */
	public static final long UNTIMED = -2;

	/**
	 * One transcript line. For tool entries, {@code text} is the tool name, {@code detail} the bounded
	 * result text, and {@code tool} is non-null. {@code thoughtMs} only applies to reasoning entries.
	 */
	public record Entry(
			long id,
			EntryKind kind,
			String text,
			String detail,
			List<ContentBlock.Image> images,
			ToolCall tool,
			long thoughtMs
	) {
		public Entry {
			text = text == null ? "" : text;
			detail = detail == null ? "" : detail;
			images = images == null ? List.of() : List.copyOf(images);
		}

		public Entry(
				long id, EntryKind kind, String text, String detail, List<ContentBlock.Image> images, ToolCall tool) {
			this(id, kind, text, detail, images, tool, 0);
		}

		public Entry(long id, EntryKind kind, String text) {
			this(id, kind, text, "", List.of(), null);
		}

		private static Entry reasoning(long id, String text, long thoughtMs) {
			return new Entry(id, EntryKind.REASONING, "", text, List.of(), null, thoughtMs);
		}

		public boolean isStillThinking() {
			return kind == EntryKind.REASONING && thoughtMs == STILL_THINKING;
		}

		private Entry withImages(List<ContentBlock.Image> newImages) {
			return new Entry(id, kind, text, detail, newImages, tool, thoughtMs);
		}
	}

	public record PendingApproval(
			String toolName,
			PermissionKind kind,
			List<String> details,
			List<PermissionRule> always,
			CompletableFuture<PermissionPolicy.Reply> decision
	) {
		public void resolve(boolean allowed) {
			decision.complete(new PermissionPolicy.Reply(allowed, ""));
		}

		/** Declines and passes what the player said on to the model. */
		public void deny(String reason) {
			decision.complete(new PermissionPolicy.Reply(false, reason));
		}
	}

	public static final int MAX_DETAIL_CHARS = 2_000;
	/** Longer result lists are counted rather than listed. */
	private static final int MAX_RESULT_ITEMS = 40;
	public static final int MAX_REASONING_CHARS = 8_000;
	public static final int MAX_RETAINED_IMAGES = 12;
	private static final int MAX_TOOL_ARGS_CHARS = 8_000;
	private static final int MAX_ENTRIES = 300;

	/** Shared by all stores so entry ids, which key cached textures, stay unique across session tabs. */
	private static final AtomicLong NEXT_ID = new AtomicLong(1);

	private final Object lock = new Object();
	private final List<Entry> entries = new ArrayList<>();
	private final Set<Long> expandedEntries = new HashSet<>();
	private boolean streamingAssistant = false;
	/** Entries of the reply being streamed, which a retry replaces. */
	private final Set<Long> liveReply = new HashSet<>();
	private volatile Activity activity = Activity.IDLE;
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
			long id = NEXT_ID.getAndIncrement();
			entries.add(new Entry(id, EntryKind.ASSISTANT, delta));
			liveReply.add(id);
			streamingAssistant = true;
		}
	}

	/** Appends streamed reasoning to the live reasoning entry (creating one if needed). */
	public void appendReasoningDelta(String delta) {
		if (delta == null || delta.isEmpty()) {
			return;
		}
		synchronized (lock) {
			if (!entries.isEmpty() && entries.getLast().isStillThinking()) {
				Entry last = entries.getLast();
				entries.set(entries.size() - 1,
						Entry.reasoning(last.id(), boundReasoning(last.detail() + delta), STILL_THINKING));
			} else if (!delta.isBlank()) {
				addReasoning(delta, STILL_THINKING);
			}
		}
	}

	/** Completes the live reasoning entry, or adds one without text if the provider shared none. */
	public void finishReasoning(long durationMs) {
		long thoughtMs = Math.max(0, durationMs);
		synchronized (lock) {
			if (!entries.isEmpty() && entries.getLast().isStillThinking()) {
				Entry last = entries.getLast();
				entries.set(entries.size() - 1, Entry.reasoning(last.id(), last.detail().strip(), thoughtMs));
			} else {
				addReasoning("", thoughtMs);
			}
		}
	}

	/** Appends reasoning from a restored session, collapsed and without a duration. */
	public void addPastReasoning(String text) {
		if (text == null || text.isBlank()) {
			return;
		}
		synchronized (lock) {
			addReasoning(text.strip(), UNTIMED);
		}
	}

	private void addReasoning(String text, long thoughtMs) {
		streamingAssistant = false;
		evictIfFull();
		long id = NEXT_ID.getAndIncrement();
		entries.add(Entry.reasoning(id, boundReasoning(text), thoughtMs));
		liveReply.add(id);
	}

	/** Keeps the newest text, which is what a live view shows. */
	private static String boundReasoning(String text) {
		return text.length() <= MAX_REASONING_CHARS
				? text
				: "…" + text.substring(text.length() - MAX_REASONING_CHARS + 1);
	}

	/** Marks the streamed reply as final, so {@link #discardAssistantStream} leaves it alone. */
	public void endAssistantStream() {
		synchronized (lock) {
			streamingAssistant = false;
			liveReply.clear();
		}
	}

	/**
	 * Drops the reply being streamed, reasoning included. A retried request streams its reply again from
	 * the start, so keeping the partial text would show it twice.
	 */
	public void discardAssistantStream() {
		synchronized (lock) {
			entries.removeIf(entry -> liveReply.contains(entry.id()));
			expandedEntries.removeAll(liveReply);
			liveReply.clear();
			streamingAssistant = false;
		}
	}

	/** Appends an error whose technical {@code detail} stays collapsed until the player expands it. */
	public void addError(String message, String detail) {
		if (message == null || message.isBlank()) {
			return;
		}
		String safeDetail = detail == null || detail.equals(message) ? "" : boundDetail(detail);
		synchronized (lock) {
			streamingAssistant = false;
			evictIfFull();
			entries.add(new Entry(NEXT_ID.getAndIncrement(), EntryKind.ERROR, message, safeDetail, List.of(), null));
		}
	}

	/**
	 * Appends a tool entry in the {@link ToolStatus#RUNNING} state.
	 */
	public void startTool(String callId, String toolName, JsonObject args) {
		if (toolName == null || toolName.isBlank()) {
			return;
		}
		String summary = ToolSummary.ofCall(toolName, args);
		ToolCall call = new ToolCall(callId, boundArgs(args), ToolStatus.RUNNING, 0, summary);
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
		// Formatted before clipping, which would leave JSON that no longer parses.
		String detail = boundDetail(ReadableJson.format(safeResult.text(), MAX_RESULT_ITEMS));
		List<ContentBlock.Image> images = boundImages(safeResult.images());
		ToolStatus finished = safeResult.isError() ? ToolStatus.ERROR : ToolStatus.OK;
		synchronized (lock) {
			for (int i = entries.size() - 1; i >= 0; i--) {
				Entry e = entries.get(i);
				if (e.tool() != null
						&& e.tool().status() == ToolStatus.RUNNING
						&& e.text().equals(toolName)
						&& Objects.equals(e.tool().callId(), callId)) {
					String summary = ToolSummary.ofResult(toolName, safeResult, e.tool().summary());
					ToolCall call = new ToolCall(callId, e.tool().args(), finished, durationMs, summary);
					entries.set(i, new Entry(e.id(), EntryKind.TOOL, toolName, detail, images, call));
					pruneOldImages();
					return;
				}
			}
			evictIfFull();
			String summary = ToolSummary.ofResult(toolName, safeResult, "");
			ToolCall call = new ToolCall(callId, "", finished, durationMs, summary);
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
		String raw = ReadableJson.format(args, ReadableJson.ALL_ITEMS);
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
			liveReply.clear();
			entries.clear();
			expandedEntries.clear();
		}
		activity = Activity.IDLE;
		estimatedTokens = 0;
	}

	public Activity activity() {
		return activity;
	}

	/** Switches activity. Repeating the current one keeps its start time, so the elapsed timer keeps counting. */
	public void setActivity(ActivityKind kind, String label) {
		String safeLabel = label == null ? "" : label;
		Activity current = activity;
		if (current.kind() == kind && current.label().equals(safeLabel)) {
			return;
		}
		activity = kind == ActivityKind.IDLE
				? Activity.IDLE
				: new Activity(kind, safeLabel, System.currentTimeMillis(), 0, 0, 0);
	}

	public void setActivity(ActivityKind kind) {
		setActivity(kind, "");
	}

	public void setRetrying(String reason, long delayMs, int attempt, int maxAttempts) {
		long now = System.currentTimeMillis();
		activity = new Activity(ActivityKind.RETRYING, reason, now, now + Math.max(0, delayMs), attempt, maxAttempts);
	}

	public void setAwaitingRetry(int attempt, int maxAttempts) {
		activity = new Activity(
				ActivityKind.AWAITING_RETRY, "", System.currentTimeMillis(), 0, attempt, maxAttempts);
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
	 * Blocks the background agent thread until the player clicks Allow/Deny in {@link AnvilScreen}, or
	 * until the run is stopped or the world is left. There is no timeout: a player who is away is notified
	 * and finds the prompt still waiting.
	 *
	 * @param cancelled whether the run has been stopped. A stop sets this before calling
	 *     {@link #cancelPendingApproval}, so one that ran before the request was published is seen here.
	 */
	public boolean awaitApproval(PermissionKind kind, String toolName, JsonObject args, BooleanSupplier cancelled) {
		return awaitReply(kind, toolName, args, List.of(), cancelled).allowed();
	}

	/**
	 * Prompts through {@link #awaitApproval}, for a tab's permission policy.
	 *
	 * @param onAsk told the tool's name just before each prompt
	 */
	public PermissionPolicy.ApprovalHandler approvalHandler(BooleanSupplier cancelled, Consumer<String> onAsk) {
		return new PermissionPolicy.ApprovalHandler() {
			@Override
			public boolean approve(PermissionKind kind, String toolName, JsonObject args) {
				return awaitApproval(kind, toolName, args, cancelled);
			}

			@Override
			public PermissionPolicy.Reply reply(
					PermissionKind kind, String toolName, JsonObject args, List<PermissionRule> always) {
				onAsk.accept(toolName);
				return awaitReply(kind, toolName, args, always, cancelled);
			}
		};
	}

	private PermissionPolicy.Reply awaitReply(
			PermissionKind kind,
			String toolName,
			JsonObject args,
			List<PermissionRule> always,
			BooleanSupplier cancelled
	) {
		List<String> details = new ArrayList<>(TranscriptLayout.approvalDetails(args));
		if (!always.isEmpty()) {
			// First, so a long argument list cannot push it out of view.
			details.addFirst(TranscriptLayout.alwaysSummary(always));
		}
		PendingApproval req = new PendingApproval(
				toolName, kind, List.copyOf(details), always, new CompletableFuture<>());
		// Switch activity first so the prompt never shows next to a stale "Running" row.
		Activity before = activity;
		activity = new Activity(ActivityKind.WAITING_APPROVAL, toolName, System.currentTimeMillis(), 0, 0, 0);
		this.pendingApproval.set(req);

		try {
			// Check only after publishing: checking first would let a stop slip in between and orphan the request.
			if (cancelled.getAsBoolean()) {
				req.resolve(false);
				return new PermissionPolicy.Reply(false, "");
			}
			return req.decision().get();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return new PermissionPolicy.Reply(false, "");
		} catch (ExecutionException e) {
			return new PermissionPolicy.Reply(false, "");
		} finally {
			this.pendingApproval.compareAndSet(req, null);
			if (activity.kind() == ActivityKind.WAITING_APPROVAL) {
				activity = before;
			}
		}
	}

	public void cancelPendingApproval() {
		PendingApproval current = this.pendingApproval.get();
		if (current != null) {
			current.resolve(false);
		}
	}
}
