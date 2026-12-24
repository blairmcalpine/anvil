package dev.anvil.mod.bridge;

import dev.anvil.core.agent.AgentConfig;
import dev.anvil.core.agent.AgentSession;
import dev.anvil.core.agent.RetryPolicy;
import dev.anvil.core.permission.PermissionDecision;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.provider.LlmProvider;
import dev.anvil.core.provider.ProviderConfig;
import dev.anvil.core.provider.ProviderFactory;
import dev.anvil.core.session.SessionLog;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.config.AnvilConfig;
import dev.anvil.mod.tools.MinecraftTools;
import dev.anvil.mod.ui.Notice;
import dev.anvil.mod.ui.SessionTabs;
import dev.anvil.mod.ui.TranscriptStore;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Owns the Anvil config and the {@link SessionWorkspace} of session tabs inside the Minecraft client.
 * All user-visible output flows exclusively through each tab's {@link TranscriptStore} (never vanilla chat).
 */
public final class AnvilRuntime implements AutoCloseable {

	private static final Logger LOG = Logger.getLogger(AnvilRuntime.class.getName());
	private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

	private final Path configDir;
	private final SessionWorkspace workspace;
	private final AtomicBoolean closed = new AtomicBoolean(false);

	private volatile AnvilConfig config;
	private volatile ProviderConfig providerConfig;

	public AnvilRuntime(Path configDir) {
		this.configDir = Objects.requireNonNull(configDir, "configDir must not be null");
		this.workspace = new SessionWorkspace(configDir.resolve("sessions").resolve("latest-session.json"));
		reload();
	}

	public void setNotifier(Consumer<Notice> notifier) {
		workspace.setNotifier(notifier);
	}

	public List<SessionTabs.Tab<SessionTab>> tabs() {
		return workspace.tabs();
	}

	public SessionTabs.Tab<SessionTab> activeTab() {
		return workspace.active();
	}

	public int activeTabIndex() {
		return workspace.activeIndex();
	}

	public void newTab() {
		if (!closed.get()) {
			workspace.newTab();
		}
	}

	public void switchTab(int tabId) {
		workspace.switchTo(tabId);
	}

	public void closeTab(int tabId) {
		workspace.closeTab(tabId);
	}

	public boolean isRunning() {
		return activeTab().content().isRunning();
	}

	public boolean canResume() {
		return activeTab().content().canResume();
	}

	private TranscriptStore transcript() {
		return activeTab().content().transcript();
	}

	public AnvilConfig currentConfig() {
		AnvilConfig cfg = this.config;
		return cfg != null ? cfg : AnvilConfig.defaults();
	}

	/** The estimated context size at which older turns are compacted. */
	public int contextTokenBudget() {
		return currentConfig().contextTokenBudget();
	}

	/** Whether sending would fail for lack of a key, so the screen can ask for one up front. */
	public boolean needsApiKey() {
		ProviderConfig current = this.providerConfig;
		return current != null && current.requiresApiKey() && current.apiKey().isBlank();
	}

	public synchronized String saveConfigAndReload(AnvilConfig updated) {
		Objects.requireNonNull(updated, "updated config must not be null");
		if (workspace.isAnyRunning()) {
			String msg = "Stop all active runs before saving settings.";
			transcript().add(TranscriptStore.EntryKind.SYSTEM, msg);
			return msg;
		}
		try {
			ProviderFactory.create(updated.toProviderConfig());
		} catch (IllegalArgumentException e) {
			String msg = "Invalid provider config: " + e.getMessage();
			transcript().add(TranscriptStore.EntryKind.ERROR, msg);
			return msg;
		}
		try {
			AnvilConfig.save(configDir.resolve("anvil.json"), updated);
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to save Anvil config", e);
			String msg = "Failed to save settings: " + e.getMessage();
			transcript().add(TranscriptStore.EntryKind.ERROR, msg);
			return msg;
		}
		reload();
		transcript().add(
				TranscriptStore.EntryKind.SYSTEM,
				"Settings saved (" + updated.provider() + " / " + updated.model() + ")."
		);
		return null;
	}

	public synchronized void allowCategoryPermanently(TranscriptStore.PendingApproval pending) {
		Objects.requireNonNull(pending, "pending must not be null");
		PermissionKind kind = pending.kind();
		workspace.allow(kind);
		AnvilConfig current = currentConfig();
		Map<String, String> nextPerms = new LinkedHashMap<>(current.permissions());
		nextPerms.put(kind.name(), PermissionDecision.ALLOW.name());
		AnvilConfig updated = new AnvilConfig(
				current.provider(),
				current.baseUrl(),
				current.apiKey(),
				current.model(),
				current.maxSteps(),
				current.contextTokenBudget(),
				current.maxRetries(),
				current.maxRetainedImages(),
				current.llmCompaction(),
				nextPerms
		);
		try {
			AnvilConfig.save(configDir.resolve("anvil.json"), updated);
			this.config = updated;
			transcript().add(TranscriptStore.EntryKind.SYSTEM, "Always allowing " + kind + " (saved to anvil.json).");
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to persist Always Allow rule for " + kind, e);
			transcript().add(TranscriptStore.EntryKind.ERROR, "Allowed in memory, failed to save anvil.json: " + e.getMessage());
		}
		pending.resolve(true);
	}

	public void onDisconnect() {
		workspace.stopAll();
	}

	public synchronized void reload() {
		if (closed.get()) {
			return;
		}
		if (workspace.isAnyRunning()) {
			transcript().add(TranscriptStore.EntryKind.SYSTEM, "Cannot reload while a task is running. Stop it first.");
			return;
		}

		AnvilConfig loaded = AnvilConfig.loadOrCreate(configDir.resolve("anvil.json"));
		ProviderConfig nextProviderConfig = loaded.toProviderConfig();
		LlmProvider provider;
		try {
			provider = ProviderFactory.create(nextProviderConfig);
		} catch (IllegalArgumentException e) {
			LOG.log(Level.WARNING, "Invalid Anvil provider configuration", e);
			transcript().add(TranscriptStore.EntryKind.ERROR, "Invalid provider config: " + e.getMessage());
			if (this.config == null) {
				this.config = loaded;
				this.providerConfig = nextProviderConfig;
			}
			return;
		}

		RetryPolicy retryPolicy = RetryPolicy.defaults().withMaxAttempts(loaded.maxRetries());
		AgentConfig agentConfig = new AgentConfig(
				AgentConfig.DEFAULT_SYSTEM_PROMPT,
				loaded.maxSteps(),
				ToolResult.DEFAULT_MAX_CHARS,
				loaded.contextTokenBudget(),
				12,
				AgentConfig.DEFAULT_MAX_OUTPUT_TOKENS,
				retryPolicy,
				loaded.maxRetainedImages(),
				AgentConfig.DEFAULT_DOOM_LOOP_THRESHOLD,
				loaded.llmCompaction(),
				AgentConfig.DEFAULT_COMPACTION_TIMEOUT_MS
		);

		this.config = loaded;
		this.providerConfig = nextProviderConfig;
		ToolRegistry tools = MinecraftTools.createDefaultRegistry();
		String stamp = LocalDateTime.now().format(STAMP);
		workspace.configure(
				(approvals, listener) -> {
					// Read the current config so a tab opened after "Always" keeps that rule.
					PermissionPolicy permissions = new PermissionPolicy(currentConfig().toPermissionMap(), approvals);
					return new SessionWorkspace.Agent(
							new AgentSession(provider, tools, permissions, agentConfig, listener), permissions);
				},
				tabId -> openSessionLog("session-" + stamp + "-tab" + tabId + ".jsonl")
		);
	}

	public void ask(String prompt) {
		if (readyForRun()) {
			workspace.ask(prompt);
		}
	}

	public void resume() {
		if (readyForRun()) {
			workspace.resume();
		}
	}

	public void steer(String message) {
		if (isRunning()) {
			workspace.steer(message);
		} else {
			ask(message);
		}
	}

	public Optional<String> withdraw(long queuedId) {
		return workspace.withdraw(queuedId);
	}

	public void stop() {
		workspace.stop();
	}

	public void clearHistory() {
		workspace.clearActive();
	}

	@Override
	public void close() {
		if (closed.compareAndSet(false, true)) {
			workspace.close();
		}
	}

	private SessionLog openSessionLog(String fileName) {
		try {
			return new SessionLog(configDir.resolve("sessions").resolve(fileName));
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to initialize session log directory under " + configDir, e);
			return null;
		}
	}

	private boolean readyForRun() {
		if (closed.get()) {
			return false;
		}
		ProviderConfig currentProvider = this.providerConfig;
		if (currentProvider == null) {
			transcript().add(TranscriptStore.EntryKind.ERROR, "Agent is not configured. Open Settings to configure a provider.");
			return false;
		}
		if (needsApiKey()) {
			transcript().add(TranscriptStore.EntryKind.ERROR, "Missing API key. Open Settings to add one.");
			return false;
		}
		return true;
	}
}
