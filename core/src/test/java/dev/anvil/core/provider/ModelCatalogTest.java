package dev.anvil.core.provider;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.anvil.core.provider.Effort.HIGH;
import static dev.anvil.core.provider.Effort.LOW;
import static dev.anvil.core.provider.Effort.MAX;
import static dev.anvil.core.provider.Effort.MEDIUM;
import static dev.anvil.core.provider.Effort.NONE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelCatalogTest {

	private static final String KEY = "test-key-123456";

	/** Replies by path and query. */
	private final Map<String, Reply> replies = new ConcurrentHashMap<>();
	private final List<String> urls = Collections.synchronizedList(new ArrayList<>());
	private final List<String> auth = Collections.synchronizedList(new ArrayList<>());
	private final CountDownLatch release = new CountDownLatch(1);
	private HttpServer server;

	private record Reply(int status, String body) {}

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			String url = exchange.getRequestURI().toString();
			urls.add(url);
			for (String header : List.of("Authorization", "x-api-key", "x-goog-api-key")) {
				String value = exchange.getRequestHeaders().getFirst(header);
				if (value != null) {
					auth.add(header + ": " + value);
				}
			}
			if (url.startsWith("/slow")) {
				try {
					release.await(5, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			Reply reply = replies.getOrDefault(url, new Reply(404, "{\"error\":{\"message\":\"no such page\"}}"));
			byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(reply.status(), body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		server.setExecutor(task -> Thread.ofVirtual().start(task));
		server.start();
	}

	@AfterEach
	void stopServer() {
		release.countDown();
		server.stop(0);
	}

	@Test
	void openAiHidesModelsThatAreNotForChat() throws Exception {
		reply("/models", "{\"data\":[{\"id\":\"gpt-5.4\"},{\"id\":\"text-embedding-3-large\"},{\"id\":\"tts-1\"},"
				+ "{\"id\":\"whisper-1\"},{\"id\":\"gpt-image-2\"},{\"id\":\"gpt-audio-mini\"},{\"id\":\"dall-e-3\"},"
				+ "{\"id\":\"omni-moderation-latest\"}],\"has_more\":true,\"last_id\":\"omni-moderation-latest\"}");
		reply("/models?after=omni-moderation-latest", "{\"data\":[{\"id\":\"o4-mini\"}],\"has_more\":false}");

		List<ModelInfo> models = fetch("openai", "");

		assertEquals(List.of("gpt-5.4", "o4-mini"), models.stream().map(ModelInfo::id).toList());
		assertEquals(ModelInfo.unknown("gpt-5.4"), models.getFirst());
		assertEquals("Authorization: Bearer " + KEY, auth.getFirst());
		assertTrue(urls.stream().noneMatch(url -> url.contains(KEY)));
	}

	@Test
	void groqGivesLimitsAndSkipsInactiveModels() throws Exception {
		reply("/models", "{\"data\":[{\"id\":\"qwen/qwen3.8-27b\",\"active\":true,\"context_window\":131072,"
				+ "\"max_completion_tokens\":16384},{\"id\":\"old\",\"active\":false},"
				+ "{\"id\":\"meta-llama/llama-prompt-guard-2-22m\",\"active\":true}]}");

		assertEquals(List.of(new ModelInfo("qwen/qwen3.8-27b", null, 131_072, 16_384, null, null, null, null, 0)),
				fetch("groq", ""));
	}

	@Test
	void anthropicPagesAndReadsCapabilities() throws Exception {
		reply("/v1/models?limit=1000", "{\"data\":[" + claude("claude-opus-5-6", "Claude Opus 5.6",
				"\"low\":{\"supported\":true},\"medium\":{\"supported\":true},\"high\":{\"supported\":true}",
				"\"adaptive\":{\"supported\":true},\"disabled\":{\"supported\":true}")
				+ "],\"has_more\":true,\"last_id\":\"claude-opus-5-6\"}");
		reply("/v1/models?limit=1000&after_id=claude-opus-5-6", "{\"data\":["
				+ claude("claude-sonnet-4-6", "Claude Sonnet 4.6",
						"\"low\":{\"supported\":true},\"max\":{\"supported\":true},\"xhigh\":{\"supported\":false}",
						"\"adaptive\":{\"supported\":true},\"disabled\":{\"supported\":true}")
				+ "," + claude("claude-haiku-4-5", "Claude Haiku 4.5", "", "\"enabled\":{\"supported\":true}")
				+ ",{\"id\":\"claude-gone\",\"lifecycle\":\"retired\"},{\"id\":\"claude-bare\",\"capabilities\":null}"
				+ "],\"has_more\":false}");

		List<ModelInfo> models = fetch("anthropic", "");

		assertEquals(List.of("claude-opus-5-6", "claude-sonnet-4-6", "claude-haiku-4-5", "claude-bare"),
				models.stream().map(ModelInfo::id).toList());
		ModelInfo opus = models.getFirst();
		assertEquals("Claude Opus 5.6", opus.displayName());
		assertEquals(1_000_000, opus.contextWindow());
		assertEquals(128_000, opus.maxOutputTokens());
		assertTrue(opus.images());
		// Thinking cannot be turned off on this one, whatever the list says.
		assertEquals(List.of(LOW, MEDIUM, HIGH), opus.efforts());
		assertEquals(List.of(NONE, LOW, MAX), models.get(1).efforts());
		assertEquals(List.of(LOW, MEDIUM, HIGH), models.get(2).efforts());
		assertNull(models.get(3).efforts());
		assertNull(models.get(3).images());
		assertEquals("x-api-key: " + KEY, auth.getFirst());
	}

	@Test
	void geminiPagesAndKeepsOnlyContentModels() throws Exception {
		reply("/v1beta/models?pageSize=1000", "{\"models\":[{\"name\":\"models/gemini-3.8-flash\","
				+ "\"displayName\":\"Gemini 3.8 Flash\",\"inputTokenLimit\":1048576,\"outputTokenLimit\":65536,"
				+ "\"thinking\":true,\"supportedGenerationMethods\":[\"generateContent\",\"countTokens\"]},"
				+ "{\"name\":\"models/text-embedding-004\",\"supportedGenerationMethods\":[\"embedContent\"]}],"
				+ "\"nextPageToken\":\"p2\"}");
		reply("/v1beta/models?pageSize=1000&pageToken=p2", "{\"models\":[{\"name\":\"models/gemma-4\","
				+ "\"thinking\":false,\"supportedGenerationMethods\":[\"generateContent\"]},"
				+ "{\"name\":\"models/gemini-3.8-flash-tts\",\"supportedGenerationMethods\":[\"generateContent\"]}]}");

		List<ModelInfo> models = fetch("gemini", "");

		assertEquals(List.of("gemini-3.8-flash", "gemma-4"), models.stream().map(ModelInfo::id).toList());
		assertEquals(1_048_576, models.getFirst().contextWindow());
		assertEquals(65_536, models.getFirst().maxOutputTokens());
		assertNull(models.getFirst().efforts());
		assertEquals(List.of(), models.get(1).efforts());
		assertEquals("x-goog-api-key: " + KEY, auth.getFirst());
		assertTrue(urls.stream().noneMatch(url -> url.contains(KEY)));
	}

	@Test
	void openRouterGivesPriceImagesAndEfforts() throws Exception {
		reply("/models", "{\"data\":[{\"id\":\"a/thinker\",\"name\":\"Thinker\",\"context_length\":200000,"
				+ "\"architecture\":{\"input_modalities\":[\"text\",\"image\"]},"
				+ "\"pricing\":{\"prompt\":\"0.000003\",\"completion\":\"0.000015\"},"
				+ "\"supported_parameters\":[\"tools\",\"reasoning\"],"
				+ "\"reasoning\":{\"supported_efforts\":[\"high\",\"low\",\"none\"],\"mandatory\":true},"
				+ "\"top_provider\":{\"max_completion_tokens\":64000}},"
				+ "{\"id\":\"a/anything\",\"supported_parameters\":[\"tools\"],\"reasoning\":{\"supported_efforts\":null},"
				+ "\"pricing\":{\"prompt\":\"-1\",\"completion\":\"-1\"}},"
				+ "{\"id\":\"a/plain\",\"supported_parameters\":[\"tools\"]},"
				+ "{\"id\":\"a/no-tools\",\"supported_parameters\":[\"temperature\"]}]}");

		List<ModelInfo> models = fetch("openrouter", "");

		assertEquals(new ModelInfo("a/thinker", "Thinker", 200_000, 64_000, true, true, List.of(LOW, HIGH),
				"$3 in, $15 out per 1M", 0), models.getFirst());
		assertEquals(Effort.values().length - 1, models.get(1).efforts().size());
		assertNull(models.get(1).price());
		assertEquals(List.of(), models.get(2).efforts());
		assertEquals(3, models.size());
	}

	@Test
	void ollamaUsesItsNativeApi() throws Exception {
		reply("/api/tags", "{\"models\":[{\"name\":\"qwen3.8\",\"model\":\"qwen3.8\"}]}");
		reply("/api/show", "{\"capabilities\":[\"completion\",\"tools\",\"thinking\"],"
				+ "\"thinking\":{\"values\":[false,true],\"default\":true},\"parameters\":\"num_ctx 16384\","
				+ "\"model_info\":{\"qwen3.context_length\":262144}}");

		ModelInfo model = fetch("ollama", "/v1").getFirst();

		assertEquals(new ModelInfo("qwen3.8", null, 16_384, 0, true, false, List.of(NONE), null, 262_144), model);
		assertTrue(auth.isEmpty() || auth.getFirst().endsWith(KEY));
	}

	@Test
	void aBadKeyIsExplainedWithoutRepeatingIt() throws Exception {
		replies.put("/models", new Reply(401, "{\"error\":{\"message\":\"Incorrect API key: " + KEY + "\"}}"));
		ModelCatalogLoader loader = loader(Runnable::run);

		loader.load(config("openai", ""), false);

		assertEquals(ModelCatalogLoader.Status.FAILED, loader.state().status());
		assertTrue(loader.state().error().contains("rejected the API key"), loader.state().error());
		assertFalse(loader.state().error().contains(KEY));
	}

	@Test
	void unsupportedEndpointsAndOfflineServersFailPlainly() {
		ModelCatalogLoader loader = loader(Runnable::run);

		loader.load(config("openai-compatible", "/nowhere"), false);
		assertTrue(loader.state().error().contains("404") || loader.state().error().contains("could not find"),
				loader.state().error());

		reply("/html/models", "<html>not an API</html>");
		loader.load(config("openai-compatible", "/html"), false);
		assertEquals(ModelCatalogLoader.Status.FAILED, loader.state().status());

		loader.load(new ProviderConfig("openai-compatible", "http://127.0.0.1:1", KEY, "", 0), false);
		assertTrue(loader.state().error().startsWith("Could not reach"), loader.state().error());
	}

	@Test
	void listsAreCachedPerKeyUntilRefreshed() {
		reply("/models", "{\"data\":[{\"id\":\"one\"}]}");
		ModelCatalogLoader loader = loader(Runnable::run);

		loader.load(config("openai", ""), false);
		loader.load(config("openai", ""), false);
		assertEquals(1, urls.size());
		assertEquals("one", loader.state().models().getFirst().id());

		loader.load(new ProviderConfig("openai", base(), "other-key", "", 0), false);
		loader.load(config("openai", ""), true);
		assertEquals(3, urls.size());
	}

	@Test
	void anAnswerForAnAbandonedRequestIsIgnored() throws Exception {
		reply("/slow/models", "{\"data\":[{\"id\":\"late\"}]}");
		reply("/models", "{\"data\":[{\"id\":\"current\"}]}");
		List<Thread> threads = new ArrayList<>();
		ModelCatalogLoader loader = loader(task -> threads.add(Thread.ofVirtual().start(task)));

		loader.load(config("openai-compatible", "/slow"), false);
		loader.load(config("openai", ""), false);
		release.countDown();
		for (Thread thread : threads) {
			thread.join(5_000);
		}

		assertEquals(List.of("current"), loader.state().models().stream().map(ModelInfo::id).toList());

		loader.load(config("openai", ""), true);
		loader.cancel();
		assertEquals(ModelCatalogLoader.Status.IDLE, loader.state().status());
	}

	@Test
	void aSlowServerTimesOut() {
		ModelCatalogLoader loader = new ModelCatalogLoader(Runnable::run, 200);

		loader.load(config("openai-compatible", "/slow"), false);

		assertEquals("The model list took too long to load.", loader.state().error());
	}

	@Test
	void clampingPrefersTheNextLevelUp() {
		assertEquals(HIGH, Effort.clamp(MEDIUM, List.of(LOW, HIGH)));
		assertEquals(HIGH, Effort.clamp(MAX, List.of(LOW, HIGH)));
		assertEquals(Effort.DEFAULT, Effort.clamp(HIGH, List.of()));
		assertEquals(Effort.DEFAULT, Effort.clamp(HIGH, null));
		assertEquals(Effort.DEFAULT, Effort.parse("extreme"));
	}

	@Test
	void keysBelongToOneAddress() {
		assertEquals(new ProviderConfig("openai", "", "", "", 0).endpoint(),
				new ProviderConfig("openai", "HTTPS://API.OpenAI.com:443/v1/", "", "", 0).endpoint());
		assertFalse(new ProviderConfig("openai", "http://api.openai.com/v1", "", "", 0).endpoint()
				.equals(new ProviderConfig("openai", "", "", "", 0).endpoint()));
		assertFalse(new ProviderConfig("openai-compatible", "https://a.example/one", "", "", 0).endpoint()
				.equals(new ProviderConfig("openai-compatible", "https://a.example/two", "", "", 0).endpoint()));
	}

	@Test
	void providerNumbersWinOverTheTableAndTheFallback() {
		assertEquals(new ModelLimits(500_000, 128_000),
				ModelLimits.resolve("anthropic", "claude-opus-5-6", 500_000, 0));
		assertEquals(ModelLimits.of("anthropic", "claude-opus-5-6"),
				ModelLimits.resolve("anthropic", "claude-opus-5-6", 0, 0));
		assertEquals(ModelLimits.UNKNOWN, ModelLimits.resolve("openai-compatible", "mystery", 0, 0));
		assertEquals(new ModelLimits(8_192, 2_048), ModelLimits.resolve("openrouter", "mystery", 8_192, 8_192));
		assertTrue(ModelLimits.resolve("ollama", "qwen3.8", 2_048, 0).contextBudget(0) > 0);
	}

	private static String claude(String id, String name, String efforts, String types) {
		return "{\"id\":\"" + id + "\",\"display_name\":\"" + name + "\",\"max_input_tokens\":1000000,"
				+ "\"max_tokens\":128000,\"capabilities\":{\"image_input\":{\"supported\":true},\"effort\":{" + efforts
				+ "},\"thinking\":{\"supported\":true,\"types\":{" + types + "}}}}";
	}

	private void reply(String url, String body) {
		replies.put(url, new Reply(200, body));
	}

	private String base() {
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	private ProviderConfig config(String type, String path) {
		return new ProviderConfig(type, base() + path, KEY, "", 0);
	}

	private List<ModelInfo> fetch(String type, String path) throws Exception {
		return ModelCatalog.fetch(config(type, path), new AtomicBoolean());
	}

	private static ModelCatalogLoader loader(java.util.concurrent.Executor executor) {
		return new ModelCatalogLoader(executor, 10_000);
	}
}
