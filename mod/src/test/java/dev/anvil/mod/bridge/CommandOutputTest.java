package dev.anvil.mod.bridge;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandOutputTest {

	@Test
	void smallBatchShowsEveryCommandAndItsOutput() {
		JsonObject out = summarize(false, List.of(
				new CommandOutput.Entry("seed", true, List.of("Seed: [42]")),
				new CommandOutput.Entry("nope", false, List.of("Unknown or incomplete command"))
		));

		assertEquals(1, out.get("succeeded").getAsInt());
		assertEquals(1, out.get("failed").getAsInt());
		assertEquals(
				"[{\"command\":\"seed\",\"output\":[\"Seed: [42]\"],\"success\":true},"
						+ "{\"command\":\"nope\",\"output\":[\"Unknown or incomplete command\"],\"success\":false}]",
				out.get("results").toString()
		);
	}

	@Test
	void largeBatchKeepsEveryFailureAndSamplesSuccesses() {
		List<CommandOutput.Entry> entries = new ArrayList<>();
		for (int i = 0; i < 1_000; i++) {
			boolean ok = i % 100 != 99;
			entries.add(new CommandOutput.Entry("setblock " + i + " 64 0 stone", ok,
					List.of(ok ? "Changed the block" : "That position is not loaded")));
		}

		JsonObject out = summarize(false, entries);

		assertEquals(990, out.get("succeeded").getAsInt());
		assertEquals(10, out.get("failed").getAsInt());
		assertEquals(10, out.getAsJsonArray("failures").size());
		assertEquals("setblock 999 64 0 stone",
				out.getAsJsonArray("failures").get(9).getAsJsonObject().get("command").getAsString());
		assertEquals(CommandOutput.SAMPLED_SUCCESSES, out.getAsJsonArray("sampleSuccesses").size());
		assertEquals(990 - CommandOutput.SAMPLED_SUCCESSES, out.get("omittedSuccesses").getAsInt());
		assertFalse(out.has("results"));
	}

	@Test
	void remoteServerSaysOutputWasNotCaptured() {
		JsonObject out = summarize(true, List.of());

		assertFalse(out.get("outputCaptured").getAsBoolean());
		assertFalse(out.has("capturedFeedback"));
		assertFalse(out.has("succeeded"));
	}

	@Test
	void remoteFeedbackIsReportedAsBestEffort() {
		RemoteFeedbackCapture capture = new RemoteFeedbackCapture();
		capture.sent(0);
		capture.offer("Changed the block", false, 1);
		JsonObject out = new JsonObject();
		new CommandOutput(true, List.of(), capture.close()).addTo(out);

		assertTrue(out.get("outputCaptured").getAsBoolean());
		assertEquals("best_effort", out.get("captureMode").getAsString());
		assertEquals("[\"Changed the block\"]", out.get("capturedFeedback").toString());
		assertFalse(out.has("omittedFeedbackLines"));
	}

	@Test
	void captureLeavesOverlayAndAnvilMessagesInChat() {
		RemoteFeedbackCapture capture = new RemoteFeedbackCapture();

		assertFalse(capture.offer("actionbar", true, 0));
		assertFalse(capture.offer("[Anvil] status", false, 0));
		assertEquals(List.of(), capture.close().lines());
	}

	@Test
	void captureCapsLinesKeepingBothEnds() {
		RemoteFeedbackCapture capture = new RemoteFeedbackCapture();
		capture.offer("x".repeat(500), false, 0);
		for (int i = 1; i < 100; i++) {
			assertTrue(capture.offer("line " + i, false, i));
		}
		CommandOutput.Feedback feedback = capture.close();

		int kept = RemoteFeedbackCapture.HEAD_LINES + RemoteFeedbackCapture.TAIL_LINES;
		assertEquals(kept, feedback.lines().size());
		assertEquals(100 - kept, feedback.omitted());
		assertEquals(CommandOutput.MAX_SAMPLED_LINE_CHARS + 3, feedback.lines().getFirst().length());
		assertEquals("line 99", feedback.lines().getLast());
	}

	@Test
	void closedCaptureTakesNothingMore() {
		RemoteFeedbackCapture capture = new RemoteFeedbackCapture();
		capture.offer("first", false, 0);
		capture.close();

		assertFalse(capture.offer("late", false, 1));
		assertEquals(List.of("first"), capture.close().lines());
	}

	@Test
	void captureSettlesSoonerOnceEveryCommandHasReplied() {
		RemoteFeedbackCapture capture = new RemoteFeedbackCapture();
		capture.sent(0);
		capture.sent(0);
		assertFalse(capture.isSettled(RemoteFeedbackCapture.NO_REPLY_WAIT_NS - 1));
		assertTrue(capture.isSettled(RemoteFeedbackCapture.NO_REPLY_WAIT_NS));

		capture.offer("one", false, 10);
		assertFalse(capture.isSettled(10 + RemoteFeedbackCapture.ALL_REPLIED_IDLE_NS));
		assertTrue(capture.isSettled(10 + RemoteFeedbackCapture.SOME_REPLIED_IDLE_NS));

		capture.offer("two", false, 20);
		assertFalse(capture.isSettled(19 + RemoteFeedbackCapture.ALL_REPLIED_IDLE_NS));
		assertTrue(capture.isSettled(20 + RemoteFeedbackCapture.ALL_REPLIED_IDLE_NS));
	}

	@Test
	void constantServerMessagesCannotHoldTheWindowOpen() {
		RemoteFeedbackCapture capture = new RemoteFeedbackCapture();
		capture.sent(0);
		capture.offer("broadcast", false, RemoteFeedbackCapture.MAX_AFTER_LAST_SEND_NS - 1);

		assertTrue(capture.isSettled(RemoteFeedbackCapture.MAX_AFTER_LAST_SEND_NS));
	}

	private static JsonObject summarize(boolean remote, List<CommandOutput.Entry> entries) {
		JsonObject out = new JsonObject();
		new CommandOutput(remote, entries).addTo(out);
		return out;
	}
}
