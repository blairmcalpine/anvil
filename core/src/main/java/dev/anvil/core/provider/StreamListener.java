package dev.anvil.core.provider;

/**
 * Receives a reply as it streams. A lambda handles reply text only.
 */
@FunctionalInterface
public interface StreamListener {

	StreamListener NONE = delta -> {};

	void onText(String delta);

	/**
	 * The model is reasoning. {@code delta} is empty when the provider signals reasoning without
	 * showing any, which still counts toward how long the model thought.
	 */
	default void onReasoning(String delta) {}

	/** The model started writing a tool call, so any reasoning before it is over. */
	default void onToolCall() {}
}
