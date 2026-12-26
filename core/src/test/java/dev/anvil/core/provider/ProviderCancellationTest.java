package dev.anvil.core.provider;

import dev.anvil.core.message.Message;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
class ProviderCancellationTest {

	@Test
	void interruptingARequestClosesTheConnection() throws Exception {
		assertInterruptClosesConnection(false);
	}

	@Test
	void interruptingAStreamAwaitingHeadersClosesTheConnection() throws Exception {
		assertInterruptClosesConnection(true);
	}

	@Test
	void stalledStreamTimesOutAsRetryableError() throws Exception {
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			LlmProvider provider = new OpenAiCompatibleProvider(new ProviderConfig(
					"openai-compatible", "http://127.0.0.1:" + server.getLocalPort(), "", "m", 1));
			LlmRequest request = new LlmRequest("", List.of(Message.user("hi")), List.of(), 16);
			StringBuilder streamed = new StringBuilder();
			AtomicReference<Exception> thrown = new AtomicReference<>();
			Thread caller = Thread.ofVirtual().start(() -> {
				try {
					provider.complete(request, new AtomicBoolean(), streamed::append);
				} catch (Exception e) {
					thrown.set(e);
				}
			});

			try (Socket socket = server.accept()) {
				String chunk = "data: {\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\n";
				socket.getOutputStream().write((
						"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
								+ "Transfer-Encoding: chunked\r\n\r\n"
								+ Integer.toHexString(chunk.length()) + "\r\n" + chunk + "\r\n"
				).getBytes(StandardCharsets.US_ASCII));
				socket.getOutputStream().flush();
				// Keep the socket open and silent until the client gives up.
				assertTrue(caller.join(Duration.ofSeconds(6)), "stalled stream should time out");
			}

			assertInstanceOf(HttpTimeoutException.class, thrown.get());
			assertTrue(streamed.toString().startsWith("Hel"));
			ProviderException classified = ErrorClassifier.fromThrowable(thrown.get(), "OpenAI-compatible", "");
			assertTrue(classified.isRetryable());
			assertEquals("The provider stopped responding.", classified.userMessage());
		}
	}

	@Test
	void stalledErrorBodyTimesOut() throws Exception {
		assertInstanceOf(HttpTimeoutException.class, failureWithStalledErrorBody(1, false));
	}

	@Test
	void stalledErrorBodyCanBeCancelled() throws Exception {
		assertInstanceOf(CancellationException.class, failureWithStalledErrorBody(60, true));
	}

	private static Exception failureWithStalledErrorBody(int timeoutSeconds, boolean cancel) throws Exception {
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			LlmProvider provider = new OpenAiCompatibleProvider(new ProviderConfig(
					"openai-compatible", "http://127.0.0.1:" + server.getLocalPort(), "", "m", timeoutSeconds));
			LlmRequest request = new LlmRequest("", List.of(Message.user("hi")), List.of(), 16);
			AtomicBoolean cancelled = new AtomicBoolean();
			AtomicReference<Exception> thrown = new AtomicReference<>();
			Thread caller = Thread.ofVirtual().start(() -> {
				try {
					provider.complete(request, cancelled, delta -> {});
				} catch (Exception e) {
					thrown.set(e);
				}
			});

			try (Socket socket = server.accept()) {
				socket.getOutputStream().write(
						"HTTP/1.1 503 Service Unavailable\r\nContent-Length: 100\r\n\r\n{"
								.getBytes(StandardCharsets.US_ASCII));
				socket.getOutputStream().flush();
				if (cancel) {
					// Long enough for the client to be reading the body, not still awaiting headers.
					Thread.sleep(500);
					cancelled.set(true);
				}
				assertTrue(caller.join(Duration.ofSeconds(6)), "stalled error body should not hang");
			}
			return thrown.get();
		}
	}

	private static void assertInterruptClosesConnection(boolean streaming) throws Exception {
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			LlmProvider provider = new OpenAiCompatibleProvider(new ProviderConfig(
					"openai-compatible", "http://127.0.0.1:" + server.getLocalPort(), "", "m", 60));
			LlmRequest request = new LlmRequest("", List.of(Message.user("hi")), List.of(), 16);
			AtomicReference<Exception> thrown = new AtomicReference<>();
			Thread caller = Thread.ofVirtual().start(() -> {
				try {
					if (streaming) {
						provider.complete(request, new AtomicBoolean(), delta -> {});
					} else {
						provider.complete(request, new AtomicBoolean());
					}
				} catch (Exception e) {
					thrown.set(e);
				}
			});

			try (Socket socket = server.accept()) {
				socket.setSoTimeout(5_000);
				InputStream in = socket.getInputStream();
				assertTrue(in.read() >= 0, "request should have started");
				caller.interrupt();
				assertTrue(closedByPeer(in), "connection should close without a response");
			}
			assertTrue(caller.join(Duration.ofSeconds(5)));
			assertInstanceOf(InterruptedException.class, thrown.get());
		}
	}

	private static boolean closedByPeer(InputStream in) throws IOException {
		try {
			while (in.read() >= 0) {
				// Drain the rest of the request.
			}
			return true;
		} catch (SocketException reset) {
			return true;
		}
	}
}
