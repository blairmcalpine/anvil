package dev.anvil.mod.bridge;

import dev.anvil.core.agent.AgentConfig;
import dev.anvil.core.agent.AgentEvent;
import dev.anvil.core.agent.AgentSession;
import dev.anvil.core.agent.RetryPolicy;
import dev.anvil.core.message.Message;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.provider.LlmProvider;
import dev.anvil.core.provider.ProviderConfig;
import dev.anvil.core.provider.ProviderFactory;
import dev.anvil.core.session.SessionLog;
import dev.anvil.core.session.SessionSnapshotStore;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.config.AnvilConfig;
import dev.anvil.mod.tools.MinecraftTools;
import dev.anvil.mod.ui.TranscriptStore;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Owns the active background executor, {@link AgentSession}, and JSONL {@link SessionLog}
 * inside the Minecraft client.
 */
public final class AnvilRuntime implements AutoCloseable {

	private static final Logger LOG = Logger.getLogger(AnvilRuntime.class.getName());
	private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

	private final Path configDir;
	private final Object snapshotLock = new Object();
	private final TranscriptStore transcript = new TranscriptStore();
	private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "anvil-agent-loop");
		t.setDaemon(true);
		return t;
	});
	private final AtomicBoolean closed = new AtomicBoolean(false);

	private volatile AnvilConfig config;
	private volatile ProviderConfig providerConfig;
	private volatile AgentSession session;
	private volatile PermissionPolicy permissionPolicy;
	private volatile SessionLog sessionLog;

	public AnvilRuntime(Path configDir) {
		this.configDir = Objects.requireNonNull(configDir, "configDir must not be null");
		reload();
	}

	public TranscriptStore transcript() {
		return transcript;
	}

	public boolean isRunning() {
		AgentSession current = this.session;
		return current != null && current.isRunning();
	}

	public boolean canResume() {
		AgentSession current = this.session;
		return current != null && current.canResume();
	}

	public AnvilConfig currentConfig() {
		AnvilConfig cfg = this.config;
		return cfg != null ? cfg : AnvilConfig.defaults();
	}

	public synchronized String saveConfigAndReload(AnvilConfig updated) {
		Objects.requireNonNull(updated, "updated config must not be null");
		if (isRunning()) {
			String msg = "Stop the active run before saving settings.";
			transcript.add(TranscriptStore.EntryKind.SYSTEM, msg);
			sayClient("§e[Anvil] " + msg);
			return msg;
		}
		try {
			ProviderFactory.create(updated.toProviderConfig());
		} catch (IllegalArgumentException e) {
			String msg = "Invalid provider config: " + e.getMessage();
			transcript.add(TranscriptStore.EntryKind.ERROR, msg);
			return msg;
		}
		try {
			AnvilConfig.save(configDir.resolve("anvil.json"), updated);
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to save Anvil config", e);
			String msg = "Failed to save settings: " + e.getMessage();
			transcript.add(TranscriptStore.EntryKind.ERROR, msg);
			return msg;
		}
		reload();
		transcript.add(TranscriptStore.EntryKind.SYSTEM, "Settings saved (" + updated.provider() + " / " + updated.model() + ").");
		return null;
	}

	public synchronized void allowCategoryPermanently(dev.anvil.core.permission.PermissionKind kind) {
		Objects.requireNonNull(kind, "kind must not be null");
		PermissionPolicy policy = this.permissionPolicy;
		if (policy != null) {
			policy.setRule(kind, dev.anvil.core.permission.PermissionDecision.ALLOW);
		}
		AnvilConfig current = currentConfig();
		java.util.Map<String, String> nextPerms = new java.util.LinkedHashMap<>(current.permissions());
		nextPerms.put(kind.name(), dev.anvil.core.permission.PermissionDecision.ALLOW.name());
		AnvilConfig updated = new AnvilConfig(
				current.provider(),
				current.baseUrl(),
				current.apiKey(),
				current.model(),
				current.maxSteps(),
				current.contextTokenBudget(),
				current.maxRetries(),
				current.maxRetainedImages(),
				nextPerms
		);
		try {
			AnvilConfig.save(configDir.resolve("anvil.json"), updated);
			this.config = updated;
			transcript.add(TranscriptStore.EntryKind.SYSTEM, "Always allowing " + kind + " (saved to anvil.json).");
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to persist Always Allow rule for " + kind, e);
			transcript.add(TranscriptStore.EntryKind.ERROR, "Allowed in memory, failed to save anvil.json: " + e.getMessage());
		}
		transcript.resolvePendingApproval(true);
	}

	public void onDisconnect() {
		transcript.cancelPendingApproval();
		stop();
	}

	public synchronized void reload() {
		if (closed.get()) {
			return;
		}
		AgentSession current = this.session;
		if (current != null && current.isRunning()) {
			sayClient("§e[Anvil] Cannot reload while a task is running. Use /anvil stop first.");
			return;
		}

		AnvilConfig loaded = AnvilConfig.loadOrCreate(configDir.resolve("anvil.json"));
		ProviderConfig nextProviderConfig = loaded.toProviderConfig();
		LlmProvider provider;
		try {
			provider = ProviderFactory.create(nextProviderConfig);
		} catch (IllegalArgumentException e) {
			LOG.log(Level.WARNING, "Invalid Anvil provider configuration", e);
			sayClient("§c[Anvil] Invalid provider config: " + e.getMessage());
			if (this.config == null) {
				this.config = loaded;
				this.providerConfig = nextProviderConfig;
			}
			return;
		}

		closeSessionLog();
		try {
			Path logFile = configDir.resolve("sessions")
					.resolve("session-" + LocalDateTime.now().format(STAMP) + ".jsonl");
			sessionLog = new SessionLog(logFile);
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to initialize session log directory under " + configDir, e);
			sessionLog = null;
		}

		ToolRegistry tools = MinecraftTools.createDefaultRegistry();
		PermissionPolicy permissions = new PermissionPolicy(
				loaded.toPermissionMap(),
				transcript::awaitApproval
		);
		RetryPolicy retryPolicy = new RetryPolicy(
				loaded.maxRetries(),
				2_000L,
				2.0,
				0.25,
				30_000L,
				90_000L
		);
		AgentConfig agentConfig = new AgentConfig(
				AgentConfig.DEFAULT_SYSTEM_PROMPT,
				loaded.maxSteps(),
				ToolResult.DEFAULT_MAX_CHARS,
				loaded.contextTokenBudget(),
				12,
				AgentConfig.DEFAULT_MAX_OUTPUT_TOKENS,
				retryPolicy,
				loaded.maxRetainedImages(),
				AgentConfig.DEFAULT_DOOM_LOOP_THRESHOLD
		);

		AgentSession previous = this.session;
		this.config = loaded;
		this.providerConfig = nextProviderConfig;
		this.permissionPolicy = permissions;
		AgentSession nextSession = new AgentSession(provider, tools, permissions, agentConfig, this::onEvent);
		this.session = nextSession;
		if (previous == null) {
			restoreSessionSnapshot(nextSession);
		}
	}

	public void ask(String prompt) {
		if (!readyForRun()) {
			return;
		}
		AgentSession current = this.session;
		if (current.isRunning()) {
			sayClient("§e[Anvil] Already running. Use /anvil steer <msg> to follow up or /anvil stop to cancel.");
			return;
		}
		transcript.add(TranscriptStore.EntryKind.USER, prompt);
		transcript.setStatus("Thinking...");
		sayClient("§7[Anvil] Thinking...");
		executor.submit(() -> {
			try {
				current.send(prompt);
			} catch (RuntimeException e) {
				LOG.log(Level.SEVERE, "Unexpected error in Anvil agent session", e);
				sayClient("§c[Anvil] Unexpected error: " + e.getMessage());
			}
		});
	}

	public void resume() {
		if (!readyForRun()) {
			return;
		}
		AgentSession current = this.session;
		if (!current.canResume()) {
			sayClient("§e[Anvil] Nothing to resume.");
			return;
		}
		sayClient("§7[Anvil] Resuming...");
		executor.submit(() -> {
			try {
				current.resume();
			} catch (RuntimeException e) {
				LOG.log(Level.SEVERE, "Unexpected error resuming Anvil agent session", e);
				sayClient("§c[Anvil] Unexpected error: " + e.getMessage());
			}
		});
	}

	public void steer(String message) {
		AgentSession current = this.session;
		if (current == null) {
			return;
		}
		if (!current.isRunning()) {
			ask(message);
			return;
		}
		transcript.add(TranscriptStore.EntryKind.USER, message);
		current.steer(message);
		sayClient("§7[Anvil] Queued follow-up message.");
	}

	public void stop() {
		transcript.cancelPendingApproval();
		AgentSession current = this.session;
		if (current != null) {
			current.stop();
			transcript.setStatus("Stopping...");
			sayClient("§7[Anvil] Cancellation requested.");
		}
	}

	public void clearHistory() {
		AgentSession current = this.session;
		if (current != null) {
			if (current.isRunning()) {
				sayClient("§e[Anvil] Cannot clear while running. Use /anvil stop first.");
				return;
			}
			current.clear();
			transcript.clear();
			synchronized (snapshotLock) {
				try {
					SessionSnapshotStore.deleteIfExists(snapshotPath());
				} catch (IOException e) {
					LOG.log(Level.WARNING, "Failed to delete session snapshot", e);
				}
			}
			sayClient("§7[Anvil] Conversation history cleared.");
		}
	}

	private Path snapshotPath() {
		return configDir.resolve("sessions").resolve("latest-session.json");
	}

	private void restoreSessionSnapshot(AgentSession target) {
		try {
			List<Message> saved;
			synchronized (snapshotLock) {
				saved = SessionSnapshotStore.load(snapshotPath());
			}
			if (!saved.isEmpty()) {
				target.restoreHistory(saved);
				transcript.add(
						TranscriptStore.EntryKind.SYSTEM,
						"Restored previous session (" + saved.size() + " messages). Press Resume or send a prompt."
				);
			}
		} catch (Exception e) {
			LOG.log(Level.WARNING, "Failed to restore previous session snapshot", e);
		}
	}

	private void persistSessionSnapshot() {
		AgentSession current = this.session;
		if (current == null) {
			return;
		}
		List<Message> history = current.history();
		if (history.isEmpty()) {
			return;
		}
		synchronized (snapshotLock) {
			try {
				SessionSnapshotStore.save(snapshotPath(), history);
			} catch (IOException e) {
				LOG.log(Level.WARNING, "Failed to save session snapshot", e);
			}
		}
	}

	@Override
	public void close() {
		if (!closed.compareAndSet(false, true)) {
			return;
		}
		transcript.cancelPendingApproval();
		AgentSession current = this.session;
		if (current != null) {
			current.stop();
		}
		executor.shutdownNow();
		try {
			if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
				LOG.warning("Anvil agent executor did not terminate within 2 seconds");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		closeSessionLog();
	}

	private boolean readyForRun() {
		if (closed.get()) {
			return false;
		}
		ProviderConfig currentProvider = this.providerConfig;
		if (this.session == null || currentProvider == null) {
			sayClient("§c[Anvil] Agent is not configured. Fix config/anvil/anvil.json and run /anvil reload.");
			return false;
		}
		if (currentProvider.requiresApiKey() && currentProvider.apiKey().isBlank()) {
			sayClient("§c[Anvil] Missing API key. Edit config/anvil/anvil.json and run /anvil reload.");
			return false;
		}
		return true;
	}

	private synchronized void closeSessionLog() {
		SessionLog current = this.sessionLog;
		this.sessionLog = null;
		if (current != null) {
			current.close();
		}
	}

	private void onEvent(AgentEvent event) {
		SessionLog log = this.sessionLog;
		if (log != null) {
			log.append(event);
		}

		switch (event) {
			case AgentEvent.TextDelta delta -> {
				transcript.appendAssistantDelta(delta.delta());
				transcript.setStatus("Streaming...");
			}
			case AgentEvent.AssistantText text -> {
				transcript.add(TranscriptStore.EntryKind.ASSISTANT, text.text());
				transcript.setStatus("Thinking...");
				sayClient("§a[Anvil] §f" + text.text());
			}
			case AgentEvent.ToolCallStart start -> {
				transcript.add(TranscriptStore.EntryKind.TOOL, start.toolName());
				transcript.setStatus("Running " + start.toolName() + "...");
				sayClient("§8[Anvil] → " + start.toolName());
			}
			case AgentEvent.RetryScheduled retry -> {
				long secs = Math.max(1, (retry.delayMs() + 999) / 1_000);
				String msg = "Retrying in " + secs + "s (" + retry.attempt() + "/" + retry.maxAttempts() + ")...";
				transcript.add(TranscriptStore.EntryKind.RETRY, msg);
				transcript.setStatus(msg);
				sayClient("§e[Anvil] " + msg);
			}
			case AgentEvent.DoomLoopDetected loop -> {
				String msg = "Breaking repeated loop on " + loop.toolName() + ".";
				transcript.add(TranscriptStore.EntryKind.SYSTEM, msg);
				sayClient("§e[Anvil] " + msg);
			}
			case AgentEvent.Error err -> {
				transcript.endAssistantStream();
				transcript.add(TranscriptStore.EntryKind.ERROR, err.message());
				transcript.setStatus("Error — press Resume");
				sayClient("§c[Anvil] Error: " + err.message() + " §7(use /anvil resume to retry)");
			}
			case AgentEvent.TurnEnd end when end.reason() == AgentEvent.StopReason.COMPLETED -> {
				transcript.endAssistantStream();
				transcript.setStatus("Idle");
			}
			case AgentEvent.TurnEnd end when end.reason() == AgentEvent.StopReason.MAX_STEPS -> {
				transcript.endAssistantStream();
				transcript.setStatus("Max steps — press Resume");
				sayClient("§e[Anvil] Reached max steps (" + end.steps() + "). Use /anvil resume to continue.");
			}
			case AgentEvent.TurnEnd end when end.reason() == AgentEvent.StopReason.CANCELLED -> {
				transcript.endAssistantStream();
				transcript.setStatus("Stopped — press Resume");
				sayClient("§7[Anvil] Stopped. Use /anvil resume to continue.");
			}
			default -> {
			}
		}
		AgentSession current = this.session;
		if (current != null) {
			transcript.setEstimatedTokens(current.snapshot().estimatedTokens());
		}
		if (event instanceof AgentEvent.TurnEnd) {
			persistSessionSnapshot();
		}
	}

	private static void sayClient(String message) {
		Minecraft client = Minecraft.getInstance();
		client.execute(() -> {
			if (client.player != null) {
				client.player.sendSystemMessage(Component.literal(message));
			}
		});
	}
}
