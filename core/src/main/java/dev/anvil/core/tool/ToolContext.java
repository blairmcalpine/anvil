package dev.anvil.core.tool;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Runtime context passed to every tool execution.
 */
public record ToolContext(AtomicBoolean cancelled, Consumer<String> logger) {

	public ToolContext {
		cancelled = cancelled == null ? new AtomicBoolean(false) : cancelled;
		logger = logger == null ? s -> {} : logger;
	}

	public boolean isCancelled() {
		return cancelled.get();
	}

	public void log(String message) {
		if (message != null) {
			logger.accept(message);
		}
	}

	public static ToolContext noop() {
		return new ToolContext(new AtomicBoolean(false), s -> {});
	}
}
