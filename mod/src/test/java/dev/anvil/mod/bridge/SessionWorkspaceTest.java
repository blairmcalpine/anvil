package dev.anvil.mod.bridge;

import com.google.gson.JsonObject;

import dev.anvil.core.agent.AgentConfig;
import dev.anvil.core.agent.AgentSession;
import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.message.Message;
import dev.anvil.core.message.Role;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.provider.LlmProvider;
import dev.anvil.core.provider.LlmRequest;
import dev.anvil.core.provider.LlmResponse;
import dev.anvil.core.session.SavedSession;
import dev.anvil.core.session.SessionDirectory;
import dev.anvil.core.session.SessionSnapshotStore;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.ui.Notice;
import dev.anvil.mod.ui.SessionTabs;
import dev.anvil.mod.ui.TranscriptStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionWorkspaceTest {

	private static final WorldId HOME = WorldId.singleplayer("New World");
	private static final WorldId OTHER = WorldId.multiplayer("play.example.net");

	@TempDir
	Path tempDir;

	/** Prompts whose replies are held until their latch opens. */
	private final Map<String, CountDownLatch> held = new ConcurrentHashMap<>();
	private final AtomicInteger toolRuns = new AtomicInteger();
	private volatile List<String> lastRequest = List.of();
	private SessionWorkspace workspace;

	@BeforeEach
	void setUp() {
		workspace = workspace();
		join(workspace, HOME);
	}

	@AfterEach
	void tearDown() {
		workspace.close();
	}

	@Test
	void runsStayWithTheTabThatStartedThem() {
		SessionTab first = workspace.active().content();
		CountDownLatch release = hold("alpha");
		workspace.ask("alpha");
		workspace.newTab();
		SessionTab second = workspace.active().content();

		assertTrue(first.isRunning());
		assertFalse(second.isRunning());
		workspace.ask("beta");
		await(() -> !second.isRunning());
		release.countDown();
		await(() -> !first.isRunning());

		assertEquals(List.of("alpha", "reply to alpha"), chat(first));
		assertEquals(List.of("beta", "reply to beta"), chat(second));
		assertEquals(List.of("alpha", "beta"), workspace.tabs().stream().map(t -> t.title()).toList());
	}

	@Test
	void permissionPromptsStayOnTheirTab() {
		SessionTab first = workspace.active().content();
		workspace.ask("use tool");
		await(() -> first.transcript().pendingApproval() != null);
		workspace.newTab();
		SessionTab second = workspace.active().content();

		assertNull(second.transcript().pendingApproval());
		assertTrue(second.transcript().snapshotEntries().isEmpty());
		assertEquals(0, toolRuns.get());

		first.transcript().pendingApproval().resolve(true);
		await(() -> !first.isRunning());
		assertEquals(1, toolRuns.get());
		assertTrue(second.transcript().snapshotEntries().isEmpty());
	}

	@Test
	void activityFollowsTheRunInsteadOfStickingOnAFinishedTool() {
		SessionTab tab = workspace.active().content();
		// The model call after the tool sees only the tool result, which has no plain text.
		CountDownLatch afterTool = hold("");
		workspace.ask("use tool");
		await(() -> tab.transcript().pendingApproval() != null);
		assertEquals(TranscriptStore.ActivityKind.WAITING_APPROVAL, tab.transcript().activity().kind());

		tab.transcript().pendingApproval().resolve(true);
		await(() -> toolRuns.get() == 1 && tab.transcript().activity().kind() == TranscriptStore.ActivityKind.THINKING);
		TranscriptStore.Entry tool = tab.transcript().snapshotEntries().stream()
				.filter(e -> e.kind() == TranscriptStore.EntryKind.TOOL)
				.findFirst()
				.orElseThrow();
		assertEquals(TranscriptStore.ToolStatus.OK, tool.tool().status());

		afterTool.countDown();
		await(() -> !tab.isRunning());
		assertTrue(tab.transcript().activity().isIdle());
	}

	@Test
	void stopAffectsOnlyTheActiveTab() {
		SessionTab first = workspace.active().content();
		CountDownLatch release = hold("alpha");
		workspace.ask("alpha");
		workspace.newTab();
		SessionTab second = workspace.active().content();
		hold("beta");
		workspace.ask("beta");

		workspace.stop();
		held.get("beta").countDown();
		await(() -> !second.isRunning());

		assertTrue(second.canResume());
		assertTrue(first.isRunning());
		release.countDown();
		await(() -> !first.isRunning());
		assertEquals(List.of("alpha", "reply to alpha"), chat(first));
	}

	@Test
	void closingARunningTabCancelsItsApprovalAndLeavesAFreshTab() {
		SessionTab first = workspace.active().content();
		workspace.ask("use tool");
		await(() -> first.transcript().pendingApproval() != null);

		workspace.closeTab(workspace.active().id());
		await(() -> !first.isRunning());

		assertEquals(0, toolRuns.get());
		assertEquals(1, workspace.tabs().size());
		assertEquals("Session 2", workspace.active().title());
		assertTrue(workspace.active().content().transcript().snapshotEntries().isEmpty());
	}

	@Test
	void theNextWorldDoesNotInheritTheConversation() {
		run("alpha");

		join(workspace, OTHER);

		assertTrue(chat(workspace.active().content()).isEmpty());
		assertEquals(1, workspace.tabs().size());
		run("beta");
		assertEquals(List.of("beta"), lastRequest);
		assertEquals(List.of("beta"), titles(workspace));

		join(workspace, HOME);
		assertEquals(List.of("alpha", "reply to alpha"), chat(workspace.active().content()));
		assertEquals(List.of("alpha"), titles(workspace));
	}

	@Test
	void aRunStillWindingDownCannotReachTheNextWorld() throws IOException {
		SessionTab old = workspace.active().content();
		CountDownLatch release = hold("alpha");
		workspace.ask("alpha");
		await(() -> lastRequest.equals(List.of("alpha")));

		join(workspace, OTHER);
		run("beta");
		release.countDown();
		await(() -> !old.isRunning());
		workspace.flush();

		assertEquals(List.of("beta"), prompts(OTHER));
		assertEquals(List.of("alpha"), prompts(HOME));
		assertEquals(List.of("beta", "reply to beta"), chat(workspace.active().content()));
	}

	@Test
	void rejoiningWhileTheOldRunWindsDownKeepsTheNewConversation() throws IOException {
		SessionTab old = workspace.active().content();
		CountDownLatch release = hold("alpha");
		workspace.ask("alpha");
		await(() -> lastRequest.equals(List.of("alpha")));

		join(workspace, OTHER);
		join(workspace, HOME);
		run("gamma");
		release.countDown();
		await(() -> !old.isRunning());
		workspace.flush();

		assertEquals(List.of("alpha", "gamma", "reply to gamma"), texts(saved(HOME).getFirst()));
	}

	@Test
	void nothingCanBeStartedAtTheTitleScreen() {
		workspace.leaveWorld();

		workspace.ask("alpha");

		assertFalse(workspace.active().content().isRunning());
		assertTrue(chat(workspace.active().content()).isEmpty());
	}

	@Test
	void everyTabIsSavedAndComesBackAfterARestart() {
		run("alpha");
		workspace.newTab();
		run("beta");
		workspace.switchTo(workspace.tabs().getFirst().id());
		restart();

		assertEquals(List.of("alpha", "beta"), titles(workspace));
		assertEquals("alpha", workspace.active().title());
		assertEquals(List.of("alpha", "reply to alpha"), chat(workspace.active().content()));
	}

	@Test
	void aFinishedConversationIsNotOfferedForContinuing() {
		run("alpha");
		restart();

		assertFalse(workspace.active().content().canResume());
		configure(workspace);
		assertFalse(workspace.active().content().canResume());
	}

	@Test
	void aStoppedConversationCanStillBeContinuedAfterARestart() {
		SessionTab tab = workspace.active().content();
		hold("alpha");
		workspace.ask("alpha");
		await(() -> lastRequest.equals(List.of("alpha")));
		workspace.stop();
		held.remove("alpha").countDown();
		await(() -> !tab.isRunning());
		restart();

		SessionTab restored = workspace.active().content();
		assertTrue(restored.canResume());
		workspace.resume();
		await(() -> !restored.isRunning());
		assertEquals(List.of("alpha", "reply to alpha"), chat(restored));
		restart();
		assertFalse(workspace.active().content().canResume());
	}

	@Test
	void aCrashMidToolLeavesAResumableFile() throws IOException {
		workspace.ask("use tool");
		await(() -> workspace.active().content().transcript().pendingApproval() != null);
		workspace.flush();

		SavedSession onDisk = saved(HOME).getFirst();
		assertTrue(onDisk.interrupted());
		ContentBlock.ToolResult result = (ContentBlock.ToolResult) onDisk.messages().getLast().blocks().getFirst();
		assertEquals("c1", result.toolCallId());
		assertTrue(result.isError());
		workspace.stop();
	}

	@Test
	void closingATabKeepsTheConversationAndItCanBeReopened() {
		run("alpha");
		workspace.closeTab(workspace.active().id());

		SessionWorkspace.SavedEntry entry = workspace.list().join().sessions().getFirst();
		assertEquals("alpha", entry.title());
		assertEquals(2, entry.messageCount());

		workspace.open(entry.id(), entry.older()).join();
		assertEquals(List.of("alpha", "reply to alpha"), chat(workspace.active().content()));
		assertEquals(1, workspace.tabs().size());
		workspace.open(entry.id(), entry.older()).join();
		assertEquals(1, workspace.tabs().size());
	}

	@Test
	void clearingStartsFreshAndKeepsTheOldConversation() {
		run("alpha");
		workspace.clearActive();

		assertTrue(chat(workspace.active().content()).isEmpty());
		assertEquals("Session 1", workspace.active().title());
		run("beta");
		assertEquals(List.of("beta"), lastRequest);
		assertEquals(List.of("beta", "alpha"),
				workspace.list().join().sessions().stream().map(SessionWorkspace.SavedEntry::title).toList());
		restart();
		assertEquals(List.of("beta"), titles(workspace));
	}

	@Test
	void deletingARunningSessionDoesNotLetItBeWrittenBack() {
		SessionTab tab = workspace.active().content();
		workspace.ask("use tool");
		await(() -> tab.transcript().pendingApproval() != null);
		workspace.flush();
		String id = workspace.list().join().sessions().getFirst().id();

		workspace.delete(id, false).join();
		await(() -> !tab.isRunning());
		workspace.flush();

		assertTrue(workspace.list().join().sessions().isEmpty());
	}

	@Test
	void theOldSingleSnapshotIsOfferedButNotAttachedToAWorld() throws IOException {
		workspace.close();
		Path legacy = tempDir.resolve("latest-session.json");
		SessionSnapshotStore.save(legacy, List.of(Message.user("old prompt"), Message.assistantText("old reply")));
		workspace = workspace();
		join(workspace, HOME);

		assertFalse(Files.exists(legacy));
		assertTrue(chat(workspace.active().content()).isEmpty());
		SessionWorkspace.SavedEntry entry = workspace.list().join().sessions().getFirst();
		assertTrue(entry.older());
		assertEquals("old prompt", entry.title());

		// Looking at it leaves it unattached; another world still sees it.
		workspace.open(entry.id(), true).join();
		assertEquals(List.of("old prompt", "old reply"), chat(workspace.active().content()));
		join(workspace, OTHER);
		assertTrue(workspace.list().join().sessions().getFirst().older());

		// Continuing it moves it into this world.
		workspace.open(entry.id(), true).join();
		run("more");
		workspace.flush();
		assertFalse(workspace.list().join().sessions().getFirst().older());
		assertEquals(1, saved(OTHER).size());
		join(workspace, HOME);
		assertTrue(workspace.list().join().sessions().isEmpty());
	}

	@Test
	void aDamagedFileNeitherBlocksTheOthersNorGetsOverwritten() throws IOException {
		run("alpha");
		workspace.newTab();
		run("beta");
		workspace.flush();
		Path damaged = directory(HOME).path().resolve(saved(HOME).getFirst().id() + ".json");
		Files.writeString(damaged, "{not json");
		restart();

		assertEquals(1, workspace.tabs().size());
		SessionWorkspace.Listing listing = workspace.list().join();
		assertEquals(1, listing.sessions().size());
		assertEquals(1, listing.unreadable());
		assertEquals("{not json", Files.readString(damaged));
		assertTrue(workspace.active().content().transcript().snapshotEntries().stream()
				.anyMatch(e -> e.kind() == TranscriptStore.EntryKind.ERROR));
	}

	@Test
	void pruningDropsTheOldestClosedSessionAndNeverAnOpenOne() throws IOException {
		SessionDirectory directory = directory(HOME);
		run("open and oldest");
		workspace.flush();
		for (int i = 0; i < SessionWorkspace.MAX_SESSIONS_PER_WORLD; i++) {
			Instant when = Instant.now().plusSeconds(60 + i);
			directory.save(new SavedSession("closed" + i, "c" + i, when, when, false, List.of(Message.user("x"))));
		}

		workspace.newTab();
		workspace.flush();

		assertEquals(SessionWorkspace.MAX_SESSIONS_PER_WORLD, directory.list().sessions().size());
		assertTrue(prompts(HOME).contains("open and oldest"));
		assertFalse(directory.contains("closed0"));
	}

	@Test
	void reconfiguringKeepsEveryTabsHistory() {
		run("alpha");
		workspace.newTab();
		SessionTab second = workspace.active().content();
		hold("beta");
		workspace.ask("beta");
		await(() -> second.isRunning() && lastRequest.equals(List.of("beta")));
		workspace.stop();
		held.get("beta").countDown();
		await(() -> !second.isRunning());

		configure(workspace);
		configure(workspace);

		assertTrue(second.canResume());
		workspace.switchTo(1);
		assertFalse(workspace.active().content().canResume());
		run("gamma");
		assertEquals(List.of("alpha", "reply to alpha", "gamma"), lastRequest);
		workspace.switchTo(2);
		run("delta");
		assertEquals("beta", lastRequest.getFirst());
	}

	@Test
	void aFollowUpStaysPendingUntilTheModelIsGivenIt() {
		SessionTab tab = workspace.active().content();
		CountDownLatch release = hold("alpha");
		workspace.ask("alpha");
		await(() -> lastRequest.equals(List.of("alpha")));

		workspace.steer("then beta");

		assertEquals(1, tab.ui().queue().pending().size());
		assertEquals(List.of("alpha"), chat(tab));
		release.countDown();
		await(() -> !tab.isRunning());
		assertTrue(tab.ui().queue().pending().isEmpty());
		assertEquals(List.of("alpha", "reply to alpha", "then beta", "reply to then beta"), chat(tab));
	}

	@Test
	void stoppingReturnsUndeliveredFollowUpsInsteadOfSendingThem() {
		SessionTab tab = workspace.active().content();
		CountDownLatch release = hold("alpha");
		workspace.ask("alpha");
		await(() -> lastRequest.equals(List.of("alpha")));
		workspace.steer("then beta");

		workspace.stop();
		release.countDown();
		await(() -> !tab.isRunning());

		assertEquals(Optional.of("then beta"), tab.ui().queue().mergeReturned(""));
		assertEquals(List.of("alpha"), chat(tab));
	}

	@Test
	void aWithdrawnFollowUpNeverReachesTheModel() {
		SessionTab tab = workspace.active().content();
		CountDownLatch release = hold("alpha");
		workspace.ask("alpha");
		await(() -> lastRequest.equals(List.of("alpha")));
		workspace.steer("then beta");

		assertEquals(Optional.of("then beta"), workspace.withdraw(tab.ui().queue().pending().getFirst().id()));
		release.countDown();
		await(() -> !tab.isRunning());

		assertEquals(List.of("alpha"), lastRequest);
		assertEquals(List.of("alpha", "reply to alpha"), chat(tab));
	}

	@Test
	void notifiesWhenARunNeedsApprovalAndWhenItFinishes() {
		List<Notice> notices = new CopyOnWriteArrayList<>();
		workspace.setNotifier(notices::add);
		SessionTab tab = workspace.active().content();

		workspace.ask("use tool");
		await(() -> tab.transcript().pendingApproval() != null);

		assertEquals(List.of(new Notice(1, "use tool", Notice.Kind.NEEDS_APPROVAL, "run_it")), notices);
		tab.transcript().pendingApproval().resolve(true);
		await(() -> !tab.isRunning());
		assertEquals(Notice.Kind.FINISHED, notices.getLast().kind());
		assertEquals(2, notices.size());
	}

	@Test
	void stoppingARunRaisesNoNotice() {
		List<Notice> notices = new CopyOnWriteArrayList<>();
		workspace.setNotifier(notices::add);
		SessionTab tab = workspace.active().content();
		CountDownLatch release = hold("alpha");
		workspace.ask("alpha");

		workspace.stop();
		release.countDown();
		await(() -> !tab.isRunning());

		assertEquals(List.of(), notices);
	}

	private SessionWorkspace workspace() {
		SessionWorkspace created = new SessionWorkspace(tempDir, Runnable::run);
		configure(created);
		return created;
	}

	private void configure(SessionWorkspace target) {
		LlmProvider provider = new FakeProvider();
		ToolRegistry tools = new ToolRegistry().register(new CommandTool());
		target.configure(
				(approvals, listener) -> {
					PermissionPolicy permissions = PermissionPolicy.safeDefaults(approvals);
					return new SessionWorkspace.Agent(
							new AgentSession(provider, tools, permissions, AgentConfig.defaults(), listener), permissions);
				},
				path -> null
		);
	}

	private CountDownLatch hold(String prompt) {
		CountDownLatch latch = new CountDownLatch(1);
		held.put(prompt, latch);
		return latch;
	}

	private void run(String prompt) {
		SessionTab tab = workspace.active().content();
		workspace.ask(prompt);
		await(() -> !tab.isRunning());
	}

	private void restart() {
		workspace.close();
		workspace = workspace();
		join(workspace, HOME);
	}

	private static void join(SessionWorkspace target, WorldId world) {
		target.joinWorld(world).join();
	}

	private SessionDirectory directory(WorldId world) {
		return new SessionDirectory(tempDir.resolve("worlds").resolve(world.directoryName()));
	}

	private List<SavedSession> saved(WorldId world) throws IOException {
		SessionDirectory directory = directory(world);
		List<SavedSession> sessions = new ArrayList<>();
		for (SessionDirectory.Summary summary : directory.list().sessions()) {
			sessions.add(directory.load(summary.id()));
		}
		return sessions;
	}

	private List<String> prompts(WorldId world) throws IOException {
		return saved(world).stream().map(s -> s.messages().getFirst().plainText()).toList();
	}

	private static List<String> texts(SavedSession session) {
		return session.messages().stream().map(Message::plainText).toList();
	}

	private static List<String> titles(SessionWorkspace target) {
		return target.tabs().stream().map(SessionTabs.Tab::title).toList();
	}

	private static List<String> chat(SessionTab tab) {
		return tab.transcript().snapshotEntries().stream()
				.filter(e -> e.kind() == TranscriptStore.EntryKind.USER || e.kind() == TranscriptStore.EntryKind.ASSISTANT)
				.map(TranscriptStore.Entry::text)
				.toList();
	}

	private static void await(BooleanSupplier condition) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (!condition.getAsBoolean()) {
			assertTrue(System.nanoTime() < deadline, "timed out");
			Thread.onSpinWait();
		}
	}

	/** Echoes the prompt, or calls the permission-gated tool once for "use tool". */
	private final class FakeProvider implements LlmProvider {
		@Override
		public String name() {
			return "fake";
		}

		@Override
		public LlmResponse complete(LlmRequest request, AtomicBoolean cancelled)
				throws InterruptedException {
			lastRequest = request.messages().stream().map(Message::plainText).toList();
			Message last = request.messages().getLast();
			String prompt = last.plainText();
			CountDownLatch latch = held.get(prompt);
			if (latch != null) {
				latch.await(5, TimeUnit.SECONDS);
			}
			if (cancelled.get()) {
				throw new InterruptedException("cancelled");
			}
			ContentBlock block = "use tool".equals(prompt) && last.role() == Role.USER
					? new ContentBlock.ToolCall("c1", "run_it", new JsonObject())
					: new ContentBlock.Text("reply to " + prompt);
			return new LlmResponse(List.of(block), "stop", LlmResponse.Usage.EMPTY);
		}
	}

	private final class CommandTool implements Tool {
		@Override
		public String name() {
			return "run_it";
		}

		@Override
		public String description() {
			return "test tool";
		}

		@Override
		public JsonObject parametersSchema() {
			return new JsonObject();
		}

		@Override
		public PermissionKind permissionKind() {
			return PermissionKind.COMMAND;
		}

		@Override
		public ToolResult execute(JsonObject arguments, ToolContext context) {
			toolRuns.incrementAndGet();
			return ToolResult.ok("done");
		}
	}
}
