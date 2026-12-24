package dev.anvil.core.provider;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Provider-agnostic interface for calling an LLM.
 * Add a new provider by implementing this interface and translating to/from canonical types.
 */
public interface LlmProvider {

	String name();

	LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) throws Exception;

	/**
	 * Optional streaming variant reporting reply text and reasoning as they arrive.
	 * Defaults to the non-streaming {@link #complete(LlmRequest, AtomicBoolean)} call.
	 */
	default LlmResponse complete(LlmRequest request, AtomicBoolean cancelled, StreamListener listener)
			throws Exception {
		return complete(request, cancelled);
	}
}
