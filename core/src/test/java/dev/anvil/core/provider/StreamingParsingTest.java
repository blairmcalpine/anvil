package dev.anvil.core.provider;

import dev.anvil.core.message.ContentBlock;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StreamingParsingTest {

	@Test
	void assemblesOpenAiTextAndFragmentedToolCalls() {
		List<String> deltas = new ArrayList<>();
		OpenAiCompatibleProvider.OpenAiStreamAccumulator acc =
				new OpenAiCompatibleProvider.OpenAiStreamAccumulator(deltas::add);

		acc.accept("{\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}");
		acc.accept("{\"choices\":[{\"delta\":{\"content\":\"lo!\"}}]}");
		acc.accept("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"function\":{\"name\":\"fill_\",\"arguments\":\"{\\\"x\\\":1\"}}]}}]}");
		acc.accept("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"box\",\"arguments\":\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}");

		LlmResponse res = acc.build();
		assertEquals(List.of("Hel", "lo!"), deltas);
		assertEquals("tool_calls", res.stopReason());
		assertEquals("Hello!", ((ContentBlock.Text) res.blocks().get(0)).text());
		ContentBlock.ToolCall call = (ContentBlock.ToolCall) res.blocks().get(1);
		assertEquals("fill_box", call.name());
		assertEquals(1, call.arguments().get("x").getAsInt());
	}

	@Test
	void assemblesAnthropicTextAndToolUseDeltas() {
		List<String> deltas = new ArrayList<>();
		AnthropicProvider.AnthropicStreamAccumulator acc =
				new AnthropicProvider.AnthropicStreamAccumulator(deltas::add);

		acc.accept("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");
		acc.accept("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hi \"}}");
		acc.accept("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"there\"}}");
		acc.accept("{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"tu_1\",\"name\":\"get_player_state\"}}");
		acc.accept("{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{}\"}}");
		acc.accept("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"}}");

		LlmResponse res = acc.build();
		assertEquals(List.of("Hi ", "there"), deltas);
		assertEquals("tool_use", res.stopReason());
		assertEquals("Hi there", ((ContentBlock.Text) res.blocks().get(0)).text());
		assertEquals("get_player_state", ((ContentBlock.ToolCall) res.blocks().get(1)).name());
	}

	@Test
	void assemblesGeminiStreamSkippingThoughtsAndPreservingThoughtSignature() {
		List<String> deltas = new ArrayList<>();
		GeminiProvider.GeminiStreamAccumulator acc =
				new GeminiProvider.GeminiStreamAccumulator(deltas::add);

		acc.accept("{\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"hmm\"}]}}]}");
		acc.accept("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Building \"}]}}]}");
		acc.accept("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"now.\"},{\"functionCall\":{\"name\":\"build_box_room\",\"args\":{\"widthX\":5}},\"thoughtSignature\":\"sig_stream\"}]}}]}");

		LlmResponse res = acc.build();
		assertEquals(List.of("Building ", "now."), deltas);
		assertEquals("Building now.", ((ContentBlock.Text) res.blocks().get(0)).text());
		ContentBlock.ToolCall call = (ContentBlock.ToolCall) res.blocks().get(1);
		assertEquals("build_box_room", call.name());
		assertEquals("sig_stream", call.thoughtSignature());
	}

	@Test
	void capturesGeminiUsageMetadataAndFinishReason() {
		GeminiProvider.GeminiStreamAccumulator acc = new GeminiProvider.GeminiStreamAccumulator(null);
		acc.accept("{\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"thinking...\"}]}}]}");
		acc.accept("{\"candidates\":[{\"finishReason\":\"MAX_TOKENS\"}],\"usageMetadata\":{\"promptTokenCount\":150,\"candidatesTokenCount\":12,\"thoughtsTokenCount\":4084}}");

		LlmResponse res = acc.build();
		assertEquals(150, res.usage().inputTokens());
		assertEquals(12, res.usage().outputTokens());
		assertEquals(4084, acc.thoughtTokens());
		assertEquals(11, acc.thoughtChars());
		assertEquals("MAX_TOKENS (thoughtChars=11, thoughtTokens=4084)", res.stopReason());
	}

	@Test
	void preservesGeminiPromptFeedbackBlockReasonWhenNoCandidates() {
		GeminiProvider.GeminiStreamAccumulator acc = new GeminiProvider.GeminiStreamAccumulator(null);
		acc.accept("{\"promptFeedback\":{\"blockReason\":\"SAFETY\"},\"usageMetadata\":{\"promptTokenCount\":42,\"candidatesTokenCount\":0}}");

		LlmResponse res = acc.build();
		assertEquals("BLOCKED:SAFETY", res.stopReason());
		assertEquals(42, res.usage().inputTokens());
		assertEquals(0, res.usage().outputTokens());
	}
}
