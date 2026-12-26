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
import dev.anvil.core.session.SessionLog;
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
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionWorkspaceTest {

	private static final String LEFT_WORLD = "[Anvil note: The player left that world";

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
		// Both tabs write lastRequest, so alpha's request must land before beta's.
		await(() -> lastRequest.equals(List.of("alpha")));
		workspace.newTab();
		SessionTab second = workspace.active().content();
		hold("beta");
		workspace.ask("beta");
		await(() -> lastRequest.equals(List.of("beta")));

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
	void theTabsFollowThePlayerAndTheModelHearsAboutTheMoveOnce() {
		run("alpha");

		workspace.leaveWorld();
		workspace.joinWorld();

		assertEquals(List.of("alpha", "reply to alpha"), chat(workspace.active().content()));
		run("beta");
		assertTrue(lastRequest.getLast().startsWith(LEFT_WORLD), lastRequest.getLast());
		assertTrue(lastRequest.getLast().endsWith("beta"), lastRequest.getLast());
		run("gamma");
		assertEquals("gamma", lastRequest.getLast());
	}

	@Test
	void aTabThatNeverRanIsNotToldAboutLeavingAWorld() {
		workspace.leaveWorld();
		workspace.joinWorld();

		run("alpha");

		assertEquals(List.of("alpha"), lastRequest);
	}

	@Test
	void leavingTheWorldStopsARunAndSavesItWithTheNote() throws IOException {
		SessionTab tab = workspace.active().content();
		CountDownLatch release = hold("alpha");
		workspace.ask("alpha");
		await(() -> lastRequest.equals(List.of("alpha")));

		workspace.leaveWorld();
		release.countDown();
		await(() -> !tab.isRunning());
		workspace.flush();

		List<String> saved = texts(saved().getFirst());
		assertEquals(2, saved.size());
		assertEquals("alpha", saved.getFirst());
		assertTrue(saved.getLast().startsWith(LEFT_WORLD), saved.getLast());
		assertTrue(saved().getFirst().interrupted());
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
	void savedTabsAreBackBeforeAnyAgentExists() {
		run("alpha");
		workspace.close();

		workspace = new SessionWorkspace(tempDir);

		assertEquals(List.of("alpha"), titles(workspace));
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
		assertEquals("alpha", lastRequest.getFirst());
		assertEquals(2, chat(restored).size());
		restart();
		assertFalse(workspace.active().content().canResume());
	}

	@Test
	void aCrashMidToolLeavesAResumableFile() throws IOException {
		workspace.ask("use tool");
		await(() -> workspace.active().content().transcript().pendingApproval() != null);
		workspace.flush();

		SavedSession onDisk = saved().getFirst();
		assertTrue(onDisk.interrupted());
		ContentBlock.ToolResult result = (ContentBlock.ToolResult) onDisk.messages().getLast().blocks().getFirst();
		assertEquals("c1", result.toolCallId());
		assertTrue(result.isError());
		workspace.stop();
	}

	@Test
	void closingATabDeletesItsConversationAndLog() throws IOException {
		configure(workspace, SessionLog::new);
		run("alpha");
		workspace.flush();
		SessionDirectory directory = new SessionDirectory(tempDir);
		String id = saved().getFirst().id();
		assertTrue(Files.exists(directory.logPath(id)));

		workspace.closeTab(workspace.active().id());
		workspace.flush();

		assertTrue(saved().isEmpty());
		assertFalse(Files.exists(directory.logPath(id)));
		restart();
		assertTrue(chat(workspace.active().content()).isEmpty());
	}

	@Test
	void closingARunningTabDoesNotLetItBeWrittenBack() throws IOException {
		SessionTab tab = workspace.active().content();
		workspace.ask("use tool");
		await(() -> tab.transcript().pendingApproval() != null);

		workspace.closeTab(workspace.active().id());
		await(() -> !tab.isRunning());
		workspace.flush();

		assertTrue(saved().isEmpty());
	}

	@Test
	void dataFromEarlierLayoutsIsNeitherLoadedNorTouched() throws IOException {
		workspace.close();
		Path legacy = tempDir.resolve("latest-session.json");
		SessionSnapshotStore.save(legacy, List.of(Message.user("old prompt"), Message.assistantText("old reply")));

		workspace = workspace();

		assertTrue(chat(workspace.active().content()).isEmpty());
		assertEquals(1, workspace.tabs().size());
		assertTrue(Files.exists(legacy));
	}

	@Test
	void aDamagedFileNeitherBlocksTheOthersNorGetsOverwritten() throws IOException {
		run("alpha");
		workspace.newTab();
		run("beta");
		workspace.close();
		Path damaged = tempDir.resolve(saved().getFirst().id() + ".json");
		Files.writeString(damaged, "{not json");

		workspace = workspace();

		assertEquals(List.of("beta"), titles(workspace));
		assertTrue(workspace.active().content().transcript().snapshotEntries().stream()
				.anyMatch(e -> e.kind() == TranscriptStore.EntryKind.ERROR));
		workspace.close();
		assertEquals("{not json", Files.readString(damaged));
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

	/** A configured workspace with the player in a world. */
	private SessionWorkspace workspace() {
		SessionWorkspace created = new SessionWorkspace(tempDir);
		configure(created);
		created.joinWorld();
		return created;
	}

	private void configure(SessionWorkspace target) {
		configure(target, path -> null);
	}

	private void configure(SessionWorkspace target, Function<Path, SessionLog> logs) {
		LlmProvider provider = new FakeProvider();
		ToolRegistry tools = new ToolRegistry().register(new CommandTool());
		target.configure(
				(approvals, listener) -> {
					PermissionPolicy permissions = PermissionPolicy.safeDefaults(approvals);
					return new SessionWorkspace.Agent(
							new AgentSession(provider, tools, permissions, AgentConfig.defaults(), listener), permissions);
				},
				logs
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
	}

	private List<SavedSession> saved() throws IOException {
		return new SessionDirectory(tempDir).loadAll().sessions();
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
