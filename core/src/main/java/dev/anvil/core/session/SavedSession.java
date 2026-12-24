package dev.anvil.core.session;

import dev.anvil.core.message.Message;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * One conversation as it is kept on disk.
 *
 * @param interrupted whether the last run ended before the model finished, so it can be continued
 */
public record SavedSession(
		String id, String title, Instant created, Instant updated, boolean interrupted, List<Message> messages) {

	public SavedSession {
		Objects.requireNonNull(id, "id must not be null");
		Objects.requireNonNull(created, "created must not be null");
		Objects.requireNonNull(updated, "updated must not be null");
		title = title == null ? "" : title;
		messages = List.copyOf(messages);
	}
}
