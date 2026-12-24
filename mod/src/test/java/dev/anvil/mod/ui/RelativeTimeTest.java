package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RelativeTimeTest {

	@Test
	void usesTheLargestUnitThatFits() {
		Instant now = Instant.parse("2026-12-24T12:00:00Z");
		assertEquals("just now", RelativeTime.since(now.minusSeconds(59), now));
		assertEquals("5 min ago", RelativeTime.since(now.minus(Duration.ofMinutes(5)), now));
		assertEquals("23 h ago", RelativeTime.since(now.minus(Duration.ofHours(23)), now));
		assertEquals("1 day ago", RelativeTime.since(now.minus(Duration.ofDays(1)), now));
		assertEquals("2 days ago", RelativeTime.since(now.minus(Duration.ofDays(2)), now));
	}
}
