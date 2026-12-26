package dev.anvil.mod.ui;

import java.util.List;
import java.util.Optional;
import java.util.function.ToIntFunction;

/**
 * Client-independent choice and wording of the one line {@link StatusHud} shows over the game.
 */
public final class HudStatus {

	/** Spinner frames and timing match the activity row in {@link TranscriptLayout}. */
	private static final String SPINNER = "⣾⣽⣻⢿⡿⣟⣯⣷";
	private static final long SPINNER_FRAME_MS = 80;
	private static final long MIN_TIMED_SECS = 2;
	private static final String ELLIPSIS = "...";

	private HudStatus() {}

	public record TabSnapshot(
			int id,
			String title,
			boolean running,
			TranscriptStore.Activity activity,
			boolean hasPendingApproval,
			String approvalToolName
	) {}

	public enum Tone {
		WORKING,
		APPROVAL,
		RETRYING,
		STOPPING,
		FINISHED,
		FAILED
	}

	/** A recent completion, pause or failure to show briefly after a run stops. */
	public record RecentNotice(int tabId, Notice.Kind kind, long expiresAtMs) {}

	/**
	 * The HUD line in parts, so a narrow screen can clip the title before anything else.
	 *
	 * @param title tab title, or {@code ""} with a single tab
	 * @param suffix what must stay readable after the status: the key to press and the count of other tabs
	 */
	public record Display(String icon, String title, String status, String suffix, Tone tone) {

		public String text() {
			return compose(title, status);
		}

		/** Clips the title first, then the status, keeping the suffix for as long as possible. */
		public String fit(int maxWidth, ToIntFunction<String> width) {
			String full = text();
			if (width.applyAsInt(full) <= maxWidth) {
				return full;
			}
			for (int end = title.length() - 1; end > 0; end--) {
				if (Character.isHighSurrogate(title.charAt(end - 1))) {
					continue;
				}
				String candidate = compose(title.substring(0, end).stripTrailing() + ELLIPSIS, status);
				if (width.applyAsInt(candidate) <= maxWidth) {
					return candidate;
				}
			}
			String untitled = compose("", status);
			if (width.applyAsInt(untitled) <= maxWidth) {
				return untitled;
			}
			for (int end = status.length() - 1; end >= 0; end--) {
				String candidate = compose("", status.substring(0, end).stripTrailing() + ELLIPSIS);
				if (width.applyAsInt(candidate) <= maxWidth) {
					return candidate;
				}
			}
			return icon;
		}

		private String compose(String shownTitle, String shownStatus) {
			String prefix = shownTitle.isEmpty() ? "" : shownTitle + ": ";
			return icon + " " + prefix + shownStatus + suffix;
		}
	}

	/**
	 * Picks the tab that most needs the player: a pending approval, then a recent failure or pause,
	 * then a retry, then work, then a recent completion, then a stop.
	 * Ties go to the active tab, then to tab order.
	 *
	 * @param keyLabel the key that opens Anvil, or {@code ""} if none is bound
	 */
	public static Optional<Display> select(List<TabSnapshot> tabs, int activeTabId, long nowMs, String keyLabel) {
		return select(tabs, List.of(), activeTabId, nowMs, keyLabel);
	}

	/**
	 * Same as {@link #select(List, int, long, String)}, also considering recent completion, pause and
	 * failure notices that replace the old vanilla toasts.
	 */
	public static Optional<Display> select(
			List<TabSnapshot> tabs,
			List<RecentNotice> notices,
			int activeTabId,
			long nowMs,
			String keyLabel) {
		TabSnapshot chosen = null;
		Tone chosenTone = null;
		Notice.Kind chosenNotice = null;
		for (TabSnapshot tab : tabs) {
			RecentNotice notice = activeNoticeFor(tab, notices, nowMs);
			Tone tone = toneOf(tab, notice);
			if (tone == null) {
				continue;
			}
			int rank = chosenTone == null ? -1 : priority(tone) - priority(chosenTone);
			if (chosenTone == null || rank > 0 || (rank == 0 && tab.id() == activeTabId)) {
				chosen = tab;
				chosenTone = tone;
				chosenNotice = notice != null && isNoticeTone(tab, tone) ? notice.kind() : null;
			}
		}
		if (chosen == null) {
			return Optional.empty();
		}

		int chosenId = chosen.id();
		long others = tabs.stream()
				.filter(tab -> tab.id() != chosenId
						&& (tab.running() || toneOf(tab, activeNoticeFor(tab, notices, nowMs)) != null))
				.count();
		String suffix = others > 0 ? " · +" + others : "";
		if (chosenTone == Tone.APPROVAL) {
			String hint = keyLabel.isBlank() ? "open /anvil" : "press " + keyLabel;
			suffix = " · " + hint + suffix;
		}
		String title = tabs.size() > 1 ? chosen.title() : "";
		String shownIcon = chosenNotice != null ? noticeIcon(chosenNotice) : icon(chosen, chosenTone, nowMs);
		String shownStatus = chosenNotice != null
				? noticeText(chosenNotice)
				: status(chosen, chosenTone, nowMs);
		return Optional.of(new Display(shownIcon, title, shownStatus, suffix, chosenTone));
	}

	private static RecentNotice activeNoticeFor(TabSnapshot tab, List<RecentNotice> notices, long nowMs) {
		if (tab.running() || tab.hasPendingApproval()) {
			return null;
		}
		for (RecentNotice notice : notices) {
			if (notice.tabId() == tab.id() && notice.expiresAtMs() > nowMs) {
				return notice;
			}
		}
		return null;
	}

	private static boolean isNoticeTone(TabSnapshot tab, Tone tone) {
		return !tab.running()
				&& !tab.hasPendingApproval()
				&& tab.activity().kind() == TranscriptStore.ActivityKind.IDLE
				&& (tone == Tone.FINISHED || tone == Tone.FAILED || tone == Tone.APPROVAL);
	}

	/** {@code null} when the tab has nothing to show. */
	private static Tone toneOf(TabSnapshot tab, RecentNotice notice) {
		if (tab.hasPendingApproval()) {
			return Tone.APPROVAL;
		}
		Tone activityTone = switch (tab.activity().kind()) {
			case IDLE -> null;
			case WAITING_APPROVAL -> Tone.APPROVAL;
			case RETRYING, AWAITING_RETRY -> Tone.RETRYING;
			case THINKING, GENERATING, RUNNING_TOOL, PREPARING_TOOL, COMPACTING -> Tone.WORKING;
			case STOPPING -> Tone.STOPPING;
		};
		if (activityTone != null) {
			return activityTone;
		}
		if (notice == null) {
			return null;
		}
		return switch (notice.kind()) {
			case FINISHED -> Tone.FINISHED;
			case PAUSED -> Tone.APPROVAL;
			case FAILED -> Tone.FAILED;
			case NEEDS_APPROVAL -> Tone.APPROVAL;
		};
	}

	private static int priority(Tone tone) {
		return switch (tone) {
			case APPROVAL -> 5;
			case FAILED -> 4;
			case RETRYING -> 3;
			case WORKING -> 2;
			case FINISHED -> 1;
			case STOPPING -> 0;
		};
	}

	private static String noticeIcon(Notice.Kind kind) {
		return switch (kind) {
			case FINISHED -> "✓";
			case PAUSED, NEEDS_APPROVAL -> "!";
			case FAILED -> "✕";
		};
	}

	private static String noticeText(Notice.Kind kind) {
		return switch (kind) {
			case FINISHED -> "Finished";
			case PAUSED -> "Paused at the step limit";
			case FAILED -> "Failed";
			case NEEDS_APPROVAL -> "Needs approval";
		};
	}

	private static String icon(TabSnapshot tab, Tone tone, long nowMs) {
		if (tone == Tone.APPROVAL) {
			return "!";
		}
		if (tone == Tone.RETRYING) {
			return "↻";
		}
		return String.valueOf(SPINNER.charAt((int) ((nowMs / SPINNER_FRAME_MS) % SPINNER.length())));
	}

	private static String status(TabSnapshot tab, Tone tone, long nowMs) {
		TranscriptStore.Activity activity = tab.activity();
		if (tone == Tone.APPROVAL) {
			// The request may be published under a different activity, such as a stop in progress.
			String tool = tab.approvalToolName() == null || tab.approvalToolName().isEmpty()
					? activity.label()
					: tab.approvalToolName();
			return tool.isEmpty() ? "Approve tool" : "Approve " + tool;
		}
		String label = activity.label();
		return switch (activity.kind()) {
			case THINKING -> "Thinking" + elapsed(activity, nowMs);
			case GENERATING -> "Writing";
			case RUNNING_TOOL -> (label.isEmpty() ? "Running tool" : "Running " + label) + elapsed(activity, nowMs);
			case PREPARING_TOOL -> "Preparing a tool call" + elapsed(activity, nowMs);
			case COMPACTING -> "Compacting" + elapsed(activity, nowMs);
			case STOPPING -> "Stopping" + elapsed(activity, nowMs);
			case RETRYING -> {
				long secs = Math.max(0, (activity.retryAtMs() - nowMs + 999) / 1_000);
				String when = secs > 0 ? "Retrying in " + secs + "s" : "Retrying…";
				yield when + " (" + activity.attempt() + "/" + activity.maxAttempts() + ")";
			}
			case AWAITING_RETRY -> "Retry " + activity.attempt() + "/" + activity.maxAttempts() + " sent"
					+ elapsed(activity, nowMs);
			case IDLE, WAITING_APPROVAL -> throw new IllegalStateException("No status for " + activity.kind());
		};
	}

	private static String elapsed(TranscriptStore.Activity activity, long nowMs) {
		long secs = Math.max(0, nowMs - activity.sinceMs()) / 1_000;
		return secs >= MIN_TIMED_SECS ? " · " + secs + "s" : "";
	}
}
