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
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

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
