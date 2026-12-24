package dev.anvil.mod.ui;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranscriptExtrasTest {

	private final TranscriptStore store = new TranscriptStore();

	@Test
	void contextShowsItsShareOfTheBudget() {
		assertEquals("~8000 tok · 25%", TranscriptLayout.contextLabel(8_000, 32_000));
		assertEquals("~8000 tok", TranscriptLayout.contextLabel(8_000, 0));
	}

	@Test
	void copyGivesTheMarkdownOfAReplyAndTheDetailOfAnError() {
		store.add(TranscriptStore.EntryKind.USER, "hi");
		store.add(TranscriptStore.EntryKind.ASSISTANT, "\n**done**");
		store.addError("Request failed.", "status 500");

		List<TranscriptStore.Entry> entries = store.snapshotEntries();

		assertEquals(Optional.empty(), TranscriptLayout.copyText(entries.get(0)));
		assertEquals(Optional.of("**done**"), TranscriptLayout.copyText(entries.get(1)));
		assertEquals(Optional.of("Request failed.\nstatus 500"), TranscriptLayout.copyText(entries.get(2)));
	}

	@Test
	void welcomeStaysUntilThereIsAConversation() {
		store.add(TranscriptStore.EntryKind.SYSTEM, "Settings saved.");
		assertTrue(Welcome.isShown(store.snapshotEntries(), false, false));
		assertFalse(Welcome.isShown(store.snapshotEntries(), false, true));
		assertFalse(Welcome.isShown(store.snapshotEntries(), true, false));

		store.add(TranscriptStore.EntryKind.USER, "hi");

		assertFalse(Welcome.isShown(store.snapshotEntries(), false, false));
	}

	@Test
	void rowsAreWrappedAgainOnlyWhenTheirStateChanges() {
		RowCache<String> cache = new RowCache<>();
		AtomicInteger wraps = new AtomicInteger();

		cache.get(1, "width 100", () -> "rows " + wraps.incrementAndGet());
		cache.endFrame();
		assertEquals("rows 1", cache.get(1, "width 100", () -> "rows " + wraps.incrementAndGet()));
		cache.endFrame();
		assertEquals("rows 2", cache.get(1, "width 80", () -> "rows " + wraps.incrementAndGet()));
		cache.endFrame();
		cache.endFrame();
		assertEquals("rows 3", cache.get(1, "width 80", () -> "rows " + wraps.incrementAndGet()));
	}
}
