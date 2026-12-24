package dev.anvil.mod.ui;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** How long ago something happened, in the few words a list row has room for. */
public final class RelativeTime {

	private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ROOT);

	private RelativeTime() {}

	public static String since(Instant then, Instant now) {
		Duration age = Duration.between(then, now);
		if (age.toMinutes() < 1) {
			return "just now";
		}
		if (age.toHours() < 1) {
			return age.toMinutes() + " min ago";
		}
		if (age.toDays() < 1) {
			return age.toHours() + " h ago";
		}
		if (age.toDays() < 30) {
			return age.toDays() + (age.toDays() == 1 ? " day ago" : " days ago");
		}
		return DATE.format(then.atZone(ZoneId.systemDefault()));
	}
}
