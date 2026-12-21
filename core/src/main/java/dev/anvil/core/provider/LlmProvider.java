package dev.anvil.core.provider;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Provider-agnostic interface for calling an LLM.
 * Add a new provider by implementing this single method and translating to/from canonical types.
 */
public interface LlmProvider {

	String name();

	LlmResponse complete(LlmRequest request, AtomicBoolean cancelled) throws Exception;
}
