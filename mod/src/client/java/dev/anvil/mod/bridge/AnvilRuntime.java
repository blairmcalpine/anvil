package dev.anvil.mod.bridge;

import dev.anvil.core.agent.AgentConfig;
import dev.anvil.core.agent.AgentEvent;
import dev.anvil.core.agent.AgentLoop;
import dev.anvil.core.permission.PermissionPolicy;
import dev.anvil.core.provider.LlmProvider;
import dev.anvil.core.provider.ProviderConfig;
import dev.anvil.core.provider.ProviderFactory;
import dev.anvil.core.session.SessionLog;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.config.AnvilConfig;
import dev.anvil.mod.tools.MinecraftTools;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Owns the active background executor, {@link AgentLoop}, and JSONL {@link SessionLog}
 * inside the Minecraft client.
 */
public final class AnvilRuntime implements AutoCloseable {

	private static final Logger LOG = Logger.getLogger(AnvilRuntime.class.getName());
	private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

	private final Path configDir;
	private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "anvil-agent-loop");
		t.setDaemon(true);
		return t;
	});
	private final AtomicBoolean running = new AtomicBoolean(false);
	private final AtomicBoolean closed = new AtomicBoolean(false);

	private volatile AnvilConfig config;
	private volatile ProviderConfig providerConfig;
	private volatile AgentLoop loop;
	private volatile SessionLog sessionLog;
	private volatile AtomicBoolean activeCancel = new AtomicBoolean(false);

	public AnvilRuntime(Path configDir) {
		this.configDir = Objects.requireNonNull(configDir, "configDir must not be null");
		reload();
	}

	public synchronized void reload() {
		if (closed.get()) {
			return;
		}
		if (running.get()) {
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
				(kind, toolName, args) -> {
					sayClient("§e[Anvil] Denied " + toolName + " (" + kind + " set to ASK; update config/anvil/anvil.json to ALLOW).");
					return false;
				}
		);
		AgentConfig agentConfig = new AgentConfig(
				AgentConfig.DEFAULT_SYSTEM_PROMPT,
				loaded.maxSteps(),
				ToolResult.DEFAULT_MAX_CHARS,
				loaded.contextTokenBudget(),
				12
		);

		this.config = loaded;
		this.providerConfig = nextProviderConfig;
		this.loop = new AgentLoop(provider, tools, permissions, agentConfig, this::onEvent);
	}

	public void ask(String prompt) {
		if (closed.get()) {
			return;
		}
		AgentLoop currentLoop = this.loop;
		ProviderConfig currentProvider = this.providerConfig;
		if (currentLoop == null || currentProvider == null) {
			sayClient("§c[Anvil] Agent is not configured. Fix config/anvil/anvil.json and run /anvil reload.");
			return;
		}
		if (currentProvider.requiresApiKey() && currentProvider.apiKey().isBlank()) {
			sayClient("§c[Anvil] Missing API key. Edit config/anvil/anvil.json and run /anvil reload.");
			return;
		}
		if (!running.compareAndSet(false, true)) {
			sayClient("§e[Anvil] Already running a task. Use /anvil stop to cancel.");
			return;
		}

		AtomicBoolean cancel = new AtomicBoolean(false);
		this.activeCancel = cancel;
		sayClient("§7[Anvil] Thinking...");

		executor.submit(() -> {
			try {
				currentLoop.run(prompt, cancel);
			} catch (RuntimeException e) {
				LOG.log(Level.SEVERE, "Unexpected error in Anvil agent loop", e);
				sayClient("§c[Anvil] Unexpected error: " + e.getMessage());
			} finally {
				running.set(false);
			}
		});
	}

	public void stop() {
		activeCancel.set(true);
		sayClient("§7[Anvil] Cancellation requested.");
	}

	public void clearHistory() {
		AgentLoop currentLoop = this.loop;
		if (currentLoop != null) {
			currentLoop.clearHistory();
			sayClient("§7[Anvil] Conversation history cleared.");
		}
	}

	@Override
	public void close() {
		if (!closed.compareAndSet(false, true)) {
			return;
		}
		activeCancel.set(true);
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
			case AgentEvent.AssistantText text -> sayClient("§a[Anvil] §f" + text.text());
			case AgentEvent.ToolCallStart start -> sayClient("§8[Anvil] → " + start.toolName());
			case AgentEvent.Error err -> sayClient("§c[Anvil] Error: " + err.message());
			case AgentEvent.TurnEnd end when end.reason() == AgentEvent.StopReason.MAX_STEPS ->
					sayClient("§e[Anvil] Reached max steps (" + end.steps() + ").");
			case AgentEvent.TurnEnd end when end.reason() == AgentEvent.StopReason.CANCELLED ->
					sayClient("§7[Anvil] Stopped.");
			default -> {
			}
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
