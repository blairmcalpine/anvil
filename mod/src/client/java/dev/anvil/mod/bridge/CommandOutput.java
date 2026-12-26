package dev.anvil.mod.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;

/**
 * What the commands of one batch reported, condensed for a tool result.
 *
 * @param remote whether commands were sent to a remote server, whose feedback cannot be matched to commands
 * @param entries outcomes of the commands run on the integrated server, in order
 * @param feedback what a remote server said while the batch ran
 */
public record CommandOutput(boolean remote, List<Entry> entries, Feedback feedback) {

	/** Batches up to this size report every command; larger ones report failures and a sample. */
	static final int FULL_REPORT_COMMANDS = 20;
	static final int SAMPLED_SUCCESSES = 3;
	static final int MAX_SAMPLED_LINE_CHARS = 200;
	static final CommandOutput NONE = new CommandOutput(false, List.of());

	public record Entry(String command, boolean success, List<String> output) {}

	/** @param omitted lines dropped from the middle to keep the result small */
	public record Feedback(List<String> lines, int omitted) {
		static final Feedback NONE = new Feedback(List.of(), 0);
	}

	public CommandOutput(boolean remote, List<Entry> entries) {
		this(remote, entries, Feedback.NONE);
	}

	public void addTo(JsonObject out) {
		if (remote) {
			addRemoteFeedback(out);
		}
		if (entries.isEmpty()) {
			return;
		}
		long succeeded = entries.stream().filter(Entry::success).count();
		out.addProperty("succeeded", succeeded);
		out.addProperty("failed", entries.size() - succeeded);

		if (entries.size() <= FULL_REPORT_COMMANDS) {
			JsonArray results = new JsonArray();
			for (Entry entry : entries) {
				JsonObject obj = toJson(entry.command(), entry.output());
				obj.addProperty("success", entry.success());
				results.add(obj);
			}
			out.add("results", results);
			return;
		}

		JsonArray failures = new JsonArray();
		JsonArray samples = new JsonArray();
		for (Entry entry : entries) {
			if (!entry.success()) {
				failures.add(toJson(entry.command(), entry.output()));
			} else if (samples.size() < SAMPLED_SUCCESSES) {
				samples.add(toJson(entry.command(), entry.output().stream().map(CommandOutput::clip).toList()));
			}
		}
		if (!failures.isEmpty()) {
			out.add("failures", failures);
		}
		if (!samples.isEmpty()) {
			out.add("sampleSuccesses", samples);
		}
		out.addProperty("omittedSuccesses", succeeded - samples.size());
	}

	private void addRemoteFeedback(JsonObject out) {
		boolean captured = !feedback.lines().isEmpty();
		out.addProperty("outputCaptured", captured);
		if (!captured) {
			out.addProperty("note", "No command output was captured from this remote server. "
					+ "Call get_recent_chat for late replies, and check the blocks if the edit matters.");
			return;
		}
		out.addProperty("captureMode", "best_effort");
		JsonArray lines = new JsonArray();
		feedback.lines().forEach(lines::add);
		out.add("capturedFeedback", lines);
		if (feedback.omitted() > 0) {
			out.addProperty("omittedFeedbackLines", feedback.omitted());
		}
		out.addProperty("note", "Remote server replies are not matched to commands: some may be missing "
				+ "or unrelated to this batch. Late replies show up in get_recent_chat.");
	}

	private static JsonObject toJson(String command, List<String> output) {
		JsonObject obj = new JsonObject();
		obj.addProperty("command", command);
		JsonArray lines = new JsonArray();
		output.forEach(lines::add);
		obj.add("output", lines);
		return obj;
	}

	static String clip(String line) {
		return line.length() <= MAX_SAMPLED_LINE_CHARS ? line : line.substring(0, MAX_SAMPLED_LINE_CHARS) + "...";
	}
}
