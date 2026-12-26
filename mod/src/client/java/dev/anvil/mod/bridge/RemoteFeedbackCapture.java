package dev.anvil.mod.bridge;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Collects the system messages a remote server sends while one batch runs.
 *
 * <p>Nothing ties a message to a command, so the window closes on timing: soon after the last send once
 * there is a reply per command, later while replies are missing, and always within a fixed limit so a
 * chatty server cannot keep the player's chat hidden. Thread-safe. Once closed it takes nothing more.
 */
final class RemoteFeedbackCapture {

	static final long ALL_REPLIED_IDLE_NS = TimeUnit.MILLISECONDS.toNanos(150);
	static final long SOME_REPLIED_IDLE_NS = TimeUnit.MILLISECONDS.toNanos(400);
	static final long NO_REPLY_WAIT_NS = TimeUnit.MILLISECONDS.toNanos(750);
	static final long MAX_AFTER_LAST_SEND_NS = TimeUnit.SECONDS.toNanos(2);

	/** Both ends are kept, so an error from the last commands of a big batch is not lost. */
	static final int HEAD_LINES = 20;
	static final int TAIL_LINES = 20;

	private final List<String> head = new ArrayList<>();
	private final Deque<String> tail = new ArrayDeque<>();
	private int received;
	private int sent;
	private long lastSendNs;
	private long lastActivityNs;
	private boolean closed;

	synchronized void sent(long nowNs) {
		sent++;
		lastSendNs = nowNs;
		lastActivityNs = nowNs;
	}

	/** @return whether the message was taken, and so should be hidden from chat */
	synchronized boolean offer(String text, boolean overlay, long nowNs) {
		if (closed || overlay || text.startsWith("[Anvil]")) {
			return false;
		}
		received++;
		lastActivityNs = nowNs;
		if (head.size() < HEAD_LINES) {
			head.add(CommandOutput.clip(text));
		} else {
			if (tail.size() == TAIL_LINES) {
				tail.removeFirst();
			}
			tail.addLast(CommandOutput.clip(text));
		}
		return true;
	}

	/** Whether to stop listening. Only meaningful once the whole batch has been sent. */
	synchronized boolean isSettled(long nowNs) {
		if (nowNs - lastSendNs >= MAX_AFTER_LAST_SEND_NS) {
			return true;
		}
		if (received == 0) {
			return nowNs - lastSendNs >= NO_REPLY_WAIT_NS;
		}
		return nowNs - lastActivityNs >= (received >= sent ? ALL_REPLIED_IDLE_NS : SOME_REPLIED_IDLE_NS);
	}

	synchronized CommandOutput.Feedback close() {
		closed = true;
		List<String> lines = new ArrayList<>(head);
		lines.addAll(tail);
		return new CommandOutput.Feedback(List.copyOf(lines), received - lines.size());
	}
}
