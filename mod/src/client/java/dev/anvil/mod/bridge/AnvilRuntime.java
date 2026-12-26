package dev.anvil.mod.bridge;

import dev.anvil.core.agent.AgentSession;
import dev.anvil.core.agent.AgentSetup;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.permission.PermissionRule;
import dev.anvil.core.provider.ProviderConfig;
import dev.anvil.core.provider.ProviderFactory;
import dev.anvil.core.session.SessionLog;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.mod.config.AnvilConfig;
import dev.anvil.mod.tools.MinecraftTools;
import dev.anvil.mod.ui.Notice;
import dev.anvil.mod.ui.SessionTabs;
import dev.anvil.mod.ui.TranscriptStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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

	private final Path configDir;
	private final SessionWorkspace workspace;
	private final AtomicBoolean closed = new AtomicBoolean(false);

	private volatile AnvilConfig config;
	private volatile ProviderConfig providerConfig;
	/** What every tab's session sends its next request with. */
	private volatile AgentSetup setup;

	public AnvilRuntime(Path configDir) {
		this.configDir = Objects.requireNonNull(configDir, "configDir must not be null");
		this.workspace = new SessionWorkspace(configDir.resolve("sessions"));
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
		return current.modelLimits().contextBudget(current.contextTokenBudget());
	}

	/** Whether sending would fail for lack of a key, so the screen can ask for one up front. */
	public boolean needsApiKey() {
		ProviderConfig current = this.providerConfig;
		return current != null && current.requiresApiKey() && current.apiKey().isBlank();
	}

	public boolean isAnyRunning() {
		return workspace.isAnyRunning();
	}

	/**
	 * Saves a choice from the Model screen. With nothing running this is an ordinary save; otherwise the
	 * tabs keep their runs and history, and use the new model from their next request.
	 */
	public synchronized String switchModel(AnvilConfig updated) {
		if (!workspace.isAnyRunning()) {
			return saveConfigAndReload(updated);
		}
		ProviderConfig next = updated.toProviderConfig();
		if (next.requiresApiKey() && next.apiKey().isBlank()) {
			return "Add an API key before switching a run to this provider.";
		}
		AgentSetup nextSetup;
		try {
			nextSetup = AgentSetups.create(updated, next);
			AnvilConfig.save(configDir.resolve("anvil.json"), updated);
		} catch (IllegalArgumentException e) {
			return "Invalid provider config: " + e.getMessage();
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to save Anvil config", e);
			return "Failed to save settings: " + e.getMessage();
		}
		this.config = updated;
		this.providerConfig = next;
		this.setup = nextSetup;
		transcript().add(
				TranscriptStore.EntryKind.SYSTEM,
				"Model changed to " + updated.model() + ". Running tabs use it from their next request.");
		return null;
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

	/** Saves the status HUD choice without rebuilding any agent. Returns why it failed, or {@code null}. */
	public synchronized String setStatusHud(boolean enabled) {
		AnvilConfig updated = currentConfig().withStatusHud(enabled);
		try {
			AnvilConfig.save(configDir.resolve("anvil.json"), updated);
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Failed to save Anvil config", e);
			return "Failed to save settings: " + e.getMessage();
		}
		this.config = updated;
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

	public boolean canUndo() {
		return UndoHistory.shared().canUndo();
	}

	public boolean canRedo() {
		return UndoHistory.shared().canRedo();
	}

	public void onJoin() {
		if (!closed.get()) {
			workspace.joinWorld();
		}
	}

	public void onDisconnect() {
		if (!closed.get()) {
			workspace.leaveWorld();
		}
	}

	public synchronized void reload() {
		if (closed.get()) {
			return;
		}
		if (workspace.isAnyRunning()) {
			transcript().add(TranscriptStore.EntryKind.SYSTEM, "Cannot reload while a task is running. Stop it first.");
			return;
		}

		AnvilConfig.Loaded read = AnvilConfig.load(configDir.resolve("anvil.json"));
		if (read.setAside() != null) {
			transcript().add(TranscriptStore.EntryKind.ERROR, "anvil.json could not be read, so Anvil is using default "
					+ "settings. Your file was kept as " + read.setAside().getFileName() + ".");
		}
		AnvilConfig loaded = read.config();
		ProviderConfig nextProviderConfig = loaded.toProviderConfig();
		AgentSetup nextSetup;
		try {
			nextSetup = AgentSetups.create(loaded, nextProviderConfig);
		} catch (IllegalArgumentException e) {
			LOG.log(Level.WARNING, "Invalid Anvil provider configuration", e);
			transcript().add(TranscriptStore.EntryKind.ERROR, "Invalid provider config: " + e.getMessage());
			if (this.config == null) {
				this.config = loaded;
				this.providerConfig = nextProviderConfig;
			}
			return;
		}

		this.config = loaded;
		this.providerConfig = nextProviderConfig;
		this.setup = nextSetup;
		ToolRegistry tools = MinecraftTools.createDefaultRegistry();
		workspace.configure(
				(approvals, listener) -> {
					// Read the current config so a tab opened after "Always" keeps that rule.
					AnvilConfig current = currentConfig();
					PermissionPolicy permissions =
							new PermissionPolicy(current.toPermissionMap(), current.rules(), approvals);
					return new SessionWorkspace.Agent(
							new AgentSession(() -> this.setup, tools, permissions, listener), permissions);
				},
				path -> new SessionLog(path, this::savedKeys)
		);
	}

	private List<String> savedKeys() {
		AnvilConfig current = currentConfig();
		List<String> keys = new ArrayList<>(current.apiKeys().values());
		keys.add(current.apiKey());
		return keys;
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
			transcript().add(TranscriptStore.EntryKind.ERROR, "Missing API key. Click the model name at the bottom to add one.");
			return false;
		}
		return true;
	}
}
