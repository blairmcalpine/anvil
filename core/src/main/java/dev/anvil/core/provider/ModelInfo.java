package dev.anvil.core.provider;

import java.util.List;

/**
 * What a provider's model list says about one model. Unknown is never guessed: token counts are 0, and
 * {@code tools}, {@code images}, {@code efforts}, and {@code price} are {@code null}. An empty
 * {@code efforts} means the model has no effort setting.
 *
 * @param trainedContext the most the model itself can hold, where that differs from what the server runs
 *     it with (Ollama)
 */
public record ModelInfo(
		String id,
		String displayName,
		int contextWindow,
		int maxOutputTokens,
		Boolean tools,
		Boolean images,
		List<Effort> efforts,
		String price,
		int trainedContext
) {
	public ModelInfo {
		displayName = displayName == null || displayName.isBlank() ? id : displayName;
		contextWindow = Math.max(0, contextWindow);
		maxOutputTokens = Math.max(0, maxOutputTokens);
		efforts = efforts == null ? null : List.copyOf(efforts);
		trainedContext = Math.max(0, trainedContext);
	}

	public static ModelInfo unknown(String id) {
		return new ModelInfo(id, id, 0, 0, null, null, null, null, 0);
	}
}
