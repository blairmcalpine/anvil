package dev.anvil.mod.ui;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import dev.anvil.core.permission.PermissionRule;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;

/**
 * Client-independent layout rules for the transcript in {@link AnvilScreen}.
 */
public final class TranscriptLayout {

	public static final int LINE_HEIGHT = 11;
	public static final int BUBBLE_PADDING_X = 7;
	public static final int BUBBLE_PADDING_Y = 5;
	/** Space above the "Try again" / "Continue" link under the last entry. */
	public static final int LINK_GAP = 3;

	private static final int BUBBLE_MAX_WIDTH_PERCENT = 72;
	/** The part of {@link #LINE_HEIGHT} below the glyphs, trimmed so bubble padding looks even. */
	private static final int LINE_LEADING = 2;
	private static final int TURN_GAP = 8;
	private static final int BLOCK_GAP = 4;
	private static final int MAX_SUMMARY_ARGS = 3;
	private static final int MAX_SUMMARY_VALUE_CHARS = 24;
	private static final String SPINNER = "⣾⣽⣻⢿⡿⣟⣯⣷";
	private static final long SPINNER_FRAME_MS = 80;
	private static final long MIN_TIMED_SECS = 2;

	private TranscriptLayout() {}

	/** Placement of a player message bubble. {@code textY} is relative to the top of the bubble. */
	public record Bubble(int x, int width, int height, int textX, int textY) {}

	/** Width at which to wrap player message text so its bubble stays within its share of the transcript. */
	public static int bubbleWrapWidth(int contentWidthPx) {
		return Math.max(1, contentWidthPx * BUBBLE_MAX_WIDTH_PERCENT / 100 - BUBBLE_PADDING_X * 2);
	}

	/**
	 * Right-aligns a bubble that hugs its wrapped text.
	 *
	 * @param contentLeftPx left edge of the transcript content
	 * @param longestLinePx width of the widest wrapped line
	 */
	public static Bubble userBubble(int contentLeftPx, int contentWidthPx, int longestLinePx, int lineCount) {
		int width = Math.min(longestLinePx, bubbleWrapWidth(contentWidthPx)) + BUBBLE_PADDING_X * 2;
		int height = lineCount * LINE_HEIGHT - LINE_LEADING + BUBBLE_PADDING_Y * 2;
		int x = contentLeftPx + contentWidthPx - width;
		return new Bubble(x, width, height, x + BUBBLE_PADDING_X, BUBBLE_PADDING_Y);
	}

	/**
	 * Vertical space above an entry. Player turns get the most room, assistant prose a little, and runs of
	 * tool and status rows stay compact.
	 *
	 * @param previous kind of the entry above, or {@code null} for the first entry
	 */
	public static int gapBetween(TranscriptStore.EntryKind previous, TranscriptStore.EntryKind next) {
		if (previous == null) {
			return 0;
		}
		if (previous == TranscriptStore.EntryKind.USER || next == TranscriptStore.EntryKind.USER) {
			return TURN_GAP;
		}
		if (previous == TranscriptStore.EntryKind.ASSISTANT || next == TranscriptStore.EntryKind.ASSISTANT) {
			return BLOCK_GAP;
		}
		return 0;
	}

	/** Space above the live activity row: a player turn above it gets the same room as a reply would. */
	public static int activityGap(TranscriptStore.EntryKind last) {
		if (last == null) {
			return 0;
		}
		return last == TranscriptStore.EntryKind.USER ? TURN_GAP : BLOCK_GAP;
	}

	/**
	 * The single compact row shown for a tool entry, collapsed or expanded. Never includes result text.
	 */
	public static String toolHeader(TranscriptStore.Entry entry, boolean expanded) {
		TranscriptStore.ToolCall call = entry.tool();
		String icon = switch (call.status()) {
			case RUNNING -> "…";
			case OK -> "✓";
			case ERROR -> "✕";
		};
		StringBuilder header = new StringBuilder(expanded ? "▾ " : "▸ ").append(icon).append(' ').append(entry.text());
		if (!call.summary().isEmpty()) {
			header.append("  ").append(call.summary());
		}
		if (call.status() != TranscriptStore.ToolStatus.RUNNING && call.durationMs() != TranscriptStore.UNTIMED) {
			header.append(" · ").append(formatDuration(call.durationMs()));
		}
		if (!entry.images().isEmpty()) {
			header.append(" · ").append(entry.images().size()).append(" img");
		}
		return header.toString();
	}

	/** The collapsed row for finished reasoning. Only offers to expand when there is text to show. */
	public static String thoughtHeader(TranscriptStore.Entry entry, boolean expanded) {
		String arrow = thoughtArrow(entry, expanded);
		long ms = entry.thoughtMs();
		if (ms == TranscriptStore.UNTIMED) {
			return arrow + "Thought";
		}
		return arrow + (ms < 1_000 ? "Thought briefly" : "Thought for " + formatThought(ms));
	}

	/**
	 * The row for reasoning that is still streaming. It animates and counts only while the activity is
	 * thinking, so it holds still once the player presses Stop.
	 */
	public static String liveThoughtHeader(
			TranscriptStore.Entry entry, boolean expanded, TranscriptStore.Activity activity, long nowMs) {
		String arrow = thoughtArrow(entry, expanded);
		if (activity.kind() != TranscriptStore.ActivityKind.THINKING) {
			return arrow + "Thinking";
		}
		long elapsedSecs = elapsedSecs(activity, nowMs);
		String time = elapsedSecs >= MIN_TIMED_SECS ? " for " + formatThought(elapsedSecs * 1_000) : "";
		return arrow + spinner(nowMs) + " Thinking" + time;
	}

	/** Whether to draw the activity row, which would only repeat a live reasoning row above it. */
	public static boolean showsActivityRow(TranscriptStore.Activity activity, List<TranscriptStore.Entry> entries) {
		return activity.kind() != TranscriptStore.ActivityKind.THINKING
				|| entries.isEmpty()
				|| !entries.getLast().isStillThinking();
	}

	private static String thoughtArrow(TranscriptStore.Entry entry, boolean expanded) {
		return entry.detail().isEmpty() ? "" : expanded ? "▾ " : "▸ ";
	}

	private static String formatThought(long ms) {
		long secs = Math.round(ms / 1000.0);
		return secs < 60 ? secs + "s" : secs / 60 + "m " + secs % 60 + "s";
	}

	/** Reasoning summaries mark their headings with {@code **}, which would show up literally. */
	public static String reasoningText(String raw) {
		return raw.replace("**", "").strip();
	}

	/**
	 * Everything a tool call was given, one line per item, so the player can see what they are approving.
	 * Unlike {@link #argSummary}, it never drops or shortens anything.
	 */
	public static List<String> approvalDetails(JsonObject args) {
		List<String> lines = new ArrayList<>();
		if (args == null) {
			return lines;
		}
		StringJoiner scalars = new StringJoiner("  ");
		for (Map.Entry<String, JsonElement> arg : args.entrySet()) {
			JsonElement value = arg.getValue();
			if (value.isJsonPrimitive()) {
				scalars.add(arg.getKey() + "=" + value.getAsString());
			} else if (value.isJsonArray() && !value.getAsJsonArray().isEmpty()) {
				lines.add(arg.getKey() + " (" + value.getAsJsonArray().size() + "):");
				value.getAsJsonArray().forEach(item ->
						lines.add("  " + (item.isJsonPrimitive() ? item.getAsString() : item.toString())));
			} else {
				lines.add(arg.getKey() + ": " + value);
			}
		}
		if (scalars.length() > 0) {
			lines.addFirst(scalars.toString());
		}
		return List.copyOf(lines);
	}

	/** What answering "Always" would let through without asking again. */
	public static String alwaysSummary(List<PermissionRule> rules) {
		StringJoiner commands = new StringJoiner(", ");
		for (PermissionRule rule : rules) {
			if (!rule.tool().equals(PermissionRule.COMMANDS_TOOL)) {
				return "\"Always\" allows every " + rule.tool() + " call.";
			}
			commands.add("/" + rule.pattern());
		}
		return "\"Always\" allows these commands: " + commands;
	}

	/** The first few scalar arguments as {@code key=value}, so a collapsed row says what the call did. */
	public static String argSummary(String argsJson) {
		if (argsJson == null || argsJson.isBlank()) {
			return "";
		}
		JsonObject args;
		try {
			JsonElement parsed = JsonParser.parseString(argsJson);
			if (!parsed.isJsonObject()) {
				return "";
			}
			args = parsed.getAsJsonObject();
		} catch (JsonParseException e) {
			// Arguments clipped for display are no longer valid JSON.
			return "";
		}
		StringJoiner out = new StringJoiner(" ");
		int shown = 0;
		for (Map.Entry<String, JsonElement> arg : args.entrySet()) {
			if (shown == MAX_SUMMARY_ARGS) {
				break;
			}
			if (!arg.getValue().isJsonPrimitive()) {
				continue;
			}
			String value = arg.getValue().getAsString();
			if (value.length() > MAX_SUMMARY_VALUE_CHARS) {
				value = value.substring(0, MAX_SUMMARY_VALUE_CHARS) + "…";
			}
			out.add(arg.getKey() + "=" + value);
			shown++;
		}
		return out.toString();
	}

	/** Which lines of a long approval prompt are in view. {@code first} counts from zero. */
	public static String scrollRange(int first, int shown, int total) {
		return "Scroll: " + (first + 1) + "-" + (first + shown) + " of " + total;
	}

	/** Context size in the header, as an estimate and a share of the budget that triggers compaction. */
	public static String contextLabel(int tokens, int budget) {
		String label = "~" + tokens + " tok";
		return budget <= 0 ? label : label + " · " + Math.round(tokens * 100.0 / budget) + "%";
	}

	/** What "Copy" puts on the clipboard: a reply's Markdown, or an error with its technical detail. */
	public static Optional<String> copyText(TranscriptStore.Entry entry) {
		return switch (entry.kind()) {
			case ASSISTANT -> Optional.of(entry.text().strip());
			case ERROR -> Optional.of(
					entry.detail().isEmpty() ? entry.text() : entry.text() + "\n" + entry.detail());
			default -> Optional.empty();
		};
	}

	public static String formatDuration(long durationMs) {
		long ms = Math.max(0, durationMs);
		if (ms < 1_000) {
			return ms + "ms";
		}
		if (ms < 60_000) {
			return String.format(Locale.ROOT, "%.1fs", ms / 1000.0);
		}
		return (ms / 60_000) + "m " + (ms % 60_000) / 1_000 + "s";
	}

	/**
	 * The live row under the newest entry, or {@code ""} when idle. Elapsed time appears once an activity
	 * has lasted long enough to be worth counting.
	 */
	public static String activityLine(TranscriptStore.Activity activity, long nowMs) {
		if (activity.isIdle()) {
			return "";
		}
		long elapsedSecs = elapsedSecs(activity, nowMs);
		String label = activity.label();
		String text = switch (activity.kind()) {
			case IDLE -> "";
			case THINKING -> "Thinking";
			case GENERATING -> "Writing";
			case RUNNING_TOOL -> label.isEmpty() ? "Running tool" : "Running " + label;
			case WAITING_APPROVAL -> "Waiting for your approval";
			case COMPACTING -> "Summarizing earlier context";
			case STOPPING -> "Stopping";
			case RETRYING -> {
				long secs = Math.max(0, (activity.retryAtMs() - nowMs + 999) / 1_000);
				String when = secs > 0 ? "retrying in " + secs + "s" : "retrying…";
				String reason = label.isEmpty() ? "Request failed." : label;
				yield reason + " " + capitalize(when) + " (" + activity.attempt() + "/" + activity.maxAttempts() + ")";
			}
			case AWAITING_RETRY ->
					"Retry " + activity.attempt() + "/" + activity.maxAttempts() + " sent. Waiting for the model";
			case PREPARING_TOOL -> "Preparing a tool call";
		};
		if (activity.kind() == TranscriptStore.ActivityKind.RETRYING) {
			return "↻ " + text;
		}
		boolean timed = activity.kind() != TranscriptStore.ActivityKind.WAITING_APPROVAL
				&& activity.kind() != TranscriptStore.ActivityKind.GENERATING;
		String icon = activity.kind() == TranscriptStore.ActivityKind.AWAITING_RETRY ? "↻" : spinner(nowMs);
		return icon + " " + text + (timed && elapsedSecs >= MIN_TIMED_SECS ? " · " + elapsedSecs + "s" : "");
	}

	private static String spinner(long nowMs) {
		return String.valueOf(SPINNER.charAt((int) ((nowMs / SPINNER_FRAME_MS) % SPINNER.length())));
	}

	private static long elapsedSecs(TranscriptStore.Activity activity, long nowMs) {
		return Math.max(0, nowMs - activity.sinceMs()) / 1_000;
	}

	private static String capitalize(String text) {
		return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
	}

	/**
	 * Picks the distance-from-bottom scroll offset after a tool entry was expanded or collapsed. A view
	 * following the tail keeps following if that leaves the header visible. Otherwise the header stays
	 * put, scrolling down only as far as needed to reveal the entry without passing its header.
	 *
	 * @param followingTail whether the view was at the bottom before the toggle
	 * @param scrollTopPx distance scrolled from the top before the toggle
	 * @param headerTopPx top of the toggled header within the new content
	 * @param entryBottomPx bottom of the toggled entry within the new content
	 */
	public static int offsetAfterToggle(
			boolean followingTail,
			int scrollTopPx,
			int headerTopPx,
			int entryBottomPx,
			int viewHeightPx,
			int maxScrollPx
	) {
		if (followingTail && headerTopPx >= maxScrollPx) {
			return 0;
		}
		int revealTopPx = Math.min(headerTopPx, entryBottomPx - viewHeightPx);
		int targetTopPx = Math.max(scrollTopPx, revealTopPx);
		return Math.max(0, Math.min(maxScrollPx, maxScrollPx - targetTopPx));
	}
}
