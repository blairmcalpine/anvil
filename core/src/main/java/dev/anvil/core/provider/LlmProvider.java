package dev.anvil.core.provider;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Provider-agnostic interface for calling an LLM.
 * Add a new provider by implementing this interface and translating to/from canonical types.
 */
public interface LlmProvider {

	String name();

	LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) throws Exception;

	/**
	 * Optional streaming variant emitting assistant text deltas as they arrive.
	 * Defaults to the non-streaming {@link #complete(LlmRequest, AtomicBoolean)} call.
	 */
	default LlmResponse complete(LlmRequest request, AtomicBoolean cancelled, Consumer<String> onTextDelta)
			throws Exception {
		return complete(request, cancelled);
	}
}
