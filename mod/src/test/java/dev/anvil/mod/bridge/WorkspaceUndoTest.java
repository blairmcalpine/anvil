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
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceUndoTest {

	@TempDir
	Path tempDir;

	private final UndoHistoryTest.FakeWorld world = new UndoHistoryTest.FakeWorld();
	private final UndoHistory history = new UndoHistory(world);
	private final List<String> prompts = new CopyOnWriteArrayList<>();
	private final CountDownLatch release = new CountDownLatch(1);
	private SessionWorkspace workspace;

	@AfterEach
	void tearDown() {
		release.countDown();
		workspace.close();
	}

	@Test
	void undoIsRefusedWhileAnyTabRuns() {
		start();
		run("build 0");
		workspace.newTab();
		workspace.ask("wait");
		SessionTab busy = workspace.active().content();
		workspace.switchTo(1);
		AtomicBoolean ran = new AtomicBoolean();

		UndoHistory.Outcome outcome = workspace.revert(() -> {
			ran.set(true);
			return history.undo(ToolContext.noop());
		});

		assertFalse(ran.get());
		assertTrue(outcome.message().contains("Stop every running tab"), outcome.message());
		assertEquals("stone", world.at(0));
		release.countDown();
		await(() -> !busy.isRunning());
	}

	@Test
	void oneUndoRevertsOneRequestAndTheModelHearsOnce() {
		start();
		run("build 0");
		run("build 1 2");

		assertTrue(workspace.revert(() -> history.undo(ToolContext.noop())).success());

		assertEquals(List.of("stone", "air", "air"), world.row(0, 2));
		run("next");
		assertTrue(prompts.getLast().startsWith("[Anvil note: The player pressed Undo"), prompts.getLast());
		assertTrue(prompts.getLast().endsWith("next"), prompts.getLast());
		run("again");
		assertEquals("again", prompts.getLast());
	}

	@Test
	void anUndoTheModelHasNotHeardAboutSurvivesARestart() {
		start();
		run("build 1");
		assertTrue(workspace.revert(() -> history.undo(ToolContext.noop())).success());

		workspace.close();
		start();

		List<Message> restored = workspace.active().content().history();
		assertTrue(restored.getLast().plainText().startsWith("[Anvil note: The player pressed Undo"));
		assertTrue(workspace.active().content().transcript().snapshotEntries().stream()
				.noneMatch(entry -> entry.text().contains("Anvil note")));
	}

	@Test
	void aTabThatHasNotRunInThisWorldHearsNothingAboutItsUndo() {
		start();
		run("build 1");
		workspace.leaveWorld();
		workspace.joinWorld();

		workspace.revert(() -> new UndoHistory.Outcome(true, "Undone.", "Something was reverted."));
		run("next");

		assertTrue(prompts.getLast().contains("left that world"), prompts.getLast());
		assertFalse(prompts.getLast().contains("Something was reverted."), prompts.getLast());
	}

	private void start() {
		workspace = new SessionWorkspace(tempDir);
		ToolRegistry tools = new ToolRegistry().register(new FillTool());
		workspace.configure(
				(approvals, listener) -> {
					PermissionPolicy permissions = PermissionPolicy.allowAll();
					return new SessionWorkspace.Agent(
							new AgentSession(new Builder(), tools, permissions, AgentConfig.defaults(), listener),
							permissions);
				},
				tabId -> null
		);
		workspace.joinWorld();
	}

	private void run(String prompt) {
		SessionTab tab = workspace.active().content();
		workspace.ask(prompt);
		await(() -> !tab.isRunning());
	}

	private static void await(java.util.function.BooleanSupplier condition) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (!condition.getAsBoolean()) {
			assertTrue(System.nanoTime() < deadline, "Timed out");
			Thread.onSpinWait();
		}
	}

	/** "build 1 2" places a block at x=1 and x=2 in two tool calls, "wait" blocks until released. */
	private final class Builder implements LlmProvider {
		@Override
		public String name() {
			return "fake";
		}

		@Override
		public LlmResponse complete(LlmRequest request, AtomicBoolean abort) throws Exception {
			Message last = request.messages().getLast();
			if (last.role() != Role.USER) {
				return text("done");
			}
			String prompt = last.plainText();
			prompts.add(prompt);
			if (prompt.equals("wait")) {
				release.await(5, TimeUnit.SECONDS);
			}
			if (!prompt.startsWith("build ")) {
				return text("ok");
			}
			List<ContentBlock> calls = new ArrayList<>();
			for (String x : prompt.substring("build ".length()).split(" ")) {
				JsonObject args = new JsonObject();
				args.addProperty("x", Integer.parseInt(x));
				calls.add(new ContentBlock.ToolCall("call-" + x, "fill", args));
			}
			return new LlmResponse(calls, "tool_use", null);
		}

		private LlmResponse text(String reply) {
			return new LlmResponse(List.of(new ContentBlock.Text(reply)), "end_turn", null);
		}
	}

	private final class FillTool implements Tool {
		@Override
		public String name() {
			return "fill";
		}

		@Override
		public String description() {
			return "Places a block.";
		}

		@Override
		public JsonObject parametersSchema() {
			return new JsonObject();
		}

		@Override
		public PermissionKind permissionKind() {
			return PermissionKind.WORLD_ACTION;
		}

		@Override
		public ToolResult execute(JsonObject arguments, ToolContext context) {
			int x = arguments.get("x").getAsInt();
			history.apply("fill_box", List.of(UndoHistory.Box.at(x, 0, 0)), null, context,
					() -> world.send(List.of("setblock " + x + " 0 0 stone"), context));
			return ToolResult.ok("placed");
		}
	}
}
