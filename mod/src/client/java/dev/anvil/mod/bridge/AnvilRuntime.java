package dev.anvil.mod.bridge;

import dev.anvil.core.agent.AgentConfig;
import dev.anvil.core.agent.AgentSession;
import dev.anvil.core.agent.RetryPolicy;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.permission.PermissionRule;
import dev.anvil.core.provider.LlmProvider;
import dev.anvil.core.provider.ModelLimits;
import dev.anvil.core.provider.ProviderConfig;
import dev.anvil.core.provider.ProviderFactory;
import dev.anvil.core.session.SessionLog;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.config.AnvilConfig;
import dev.anvil.mod.tools.MinecraftTools;
import dev.anvil.mod.ui.Notice;
import dev.anvil.mod.ui.SessionTabs;
import dev.anvil.mod.ui.TranscriptStore;

import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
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

	private final Path configDir;
	private final SessionWorkspace workspace;
	private final AtomicBoolean closed = new AtomicBoolean(false);

	private volatile AnvilConfig config;
	private volatile ProviderConfig providerConfig;

	public AnvilRuntime(Path configDir) {
		this.configDir = Objects.requireNonNull(configDir, "configDir must not be null");
		this.workspace = new SessionWorkspace(
				configDir.resolve("sessions"), task -> Minecraft.getInstance().execute(task));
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
		AnvilConfig current = currentConfig();
		return ModelLimits.of(current.provider(), current.model()).contextBudget(current.contextTokenBudget());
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

	/** Answers a prompt with "Always": remembers the rules it offered and lets the call run. */
	public synchronized void allowAlways(TranscriptStore.PendingApproval pending) {
		Objects.requireNonNull(pending, "pending must not be null");
		List<PermissionRule> added = pending.always();
		if (added.isEmpty()) {
			return;
		}
		workspace.allow(added);
		AnvilConfig updated = currentConfig().withRules(added);
		this.config = updated;
		try {
			AnvilConfig.save(configDir.resolve("anvil.json"), updated);
			transcript().add(TranscriptStore.EntryKind.SYSTEM, "Rule saved to anvil.json. Remove it in Settings.");
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to persist Always Allow rules " + added, e);
			transcript().add(TranscriptStore.EntryKind.ERROR, "Allowed in memory, failed to save anvil.json: " + e.getMessage());
		}
		pending.resolve(true);
	}

	/** Blocks until done, so call it off the game thread. */
	public UndoHistory.Outcome undo() {
		return workspace.revert(() -> UndoHistory.shared().undo(ToolContext.noop()));
	}

	/** Blocks until done, so call it off the game thread. */
	public UndoHistory.Outcome redo() {
		return workspace.revert(() -> UndoHistory.shared().redo(ToolContext.noop()));
	}

	public void onJoin(WorldId world) {
		if (!closed.get()) {
			workspace.joinWorld(world);
		}
	}

	public void onDisconnect() {
		if (!closed.get()) {
			workspace.leaveWorld();
		}
	}

	public CompletableFuture<SessionWorkspace.Listing> listSessions() {
		return workspace.list();
	}

	public Set<String> openSessionIds() {
		return workspace.openSessionIds();
	}

	public void openSession(String id, boolean older) {
		workspace.open(id, older);
	}

	public CompletableFuture<Void> deleteSession(String id, boolean older) {
		return workspace.delete(id, older);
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
		ModelLimits limits = ModelLimits.of(nextProviderConfig.type(), nextProviderConfig.model());
		AgentConfig agentConfig = new AgentConfig(
				AgentConfig.DEFAULT_SYSTEM_PROMPT,
				loaded.maxSteps(),
				ToolResult.DEFAULT_MAX_CHARS,
				limits.contextBudget(loaded.contextTokenBudget()),
				0,
				limits.requestOutputTokens(),
				retryPolicy,
				loaded.maxRetainedImages(),
				AgentConfig.DEFAULT_DOOM_LOOP_THRESHOLD,
				loaded.llmCompaction(),
				AgentConfig.DEFAULT_COMPACTION_TIMEOUT_MS
		);

		this.config = loaded;
		this.providerConfig = nextProviderConfig;
		ToolRegistry tools = MinecraftTools.createDefaultRegistry();
		workspace.configure(
				(approvals, listener) -> {
					// Read the current config so a tab opened after "Always" keeps that rule.
					AnvilConfig current = currentConfig();
					PermissionPolicy permissions =
							new PermissionPolicy(current.toPermissionMap(), current.rules(), approvals);
					return new SessionWorkspace.Agent(
							new AgentSession(provider, tools, permissions, agentConfig, listener), permissions);
				},
				path -> new SessionLog(path, nextProviderConfig.apiKey())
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
