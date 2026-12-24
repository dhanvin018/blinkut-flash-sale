package com.blinkut.checkout.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** DECISIONS #104: a dropped connection (e.g. inventory restarted under a pooled keep-alive) is retried once. */
class InventoryClientTest {

    /** A server that closes the first {@code drops} connections without answering, then answers 200. */
    private static ServerSocket server(int drops, AtomicInteger connections, UUID id) throws IOException {
        ServerSocket ss = new ServerSocket(0);
        Thread.ofVirtual().start(() -> {
            while (!ss.isClosed()) {
                try (Socket s = ss.accept()) {
                    if (connections.incrementAndGet() <= drops) {
                        continue; // close without a response: "Unexpected end of file"
                    }
                    s.getInputStream().read(new byte[4096]);
                    String body = "{\"reservation_id\":\"" + id + "\",\"user_id\":\"u\",\"store_id\":\"s\","
                            + "\"product_id\":\"p\",\"qty\":1,\"status\":\"HELD\",\"live\":true}";
                    OutputStream out = s.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                            + "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + body)
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException ignored) {
                    // closed
                }
            }
        });
        return ss;
    }

    @Test
    void droppedConnectionsBeyondTheJdkRetryAreRetriedOnce() throws Exception {
        // HttpURLConnection already repeats a GET once on a dropped connection; 2 drops get past it,
        // and our one retry (DECISIONS #104) succeeds on the 3rd connection.
        UUID id = UUID.randomUUID();
        AtomicInteger connections = new AtomicInteger();
        try (ServerSocket ss = server(2, connections, id)) {
            InventoryClient client = new InventoryClient("http://localhost:" + ss.getLocalPort(), Duration.ofSeconds(2));
            assertThat(client.reservation(id)).hasValueSatisfying(r -> assertThat(r.live()).isTrue());
            assertThat(connections.get()).isEqualTo(3);
        }
    }

    @Test
    void aDeadUpstreamIsReportedAsUnavailableAfterBoundedTries() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        try (ServerSocket ss = server(100, connections, UUID.randomUUID())) {
            InventoryClient client = new InventoryClient("http://localhost:" + ss.getLocalPort(), Duration.ofSeconds(2));
            assertThatThrownBy(() -> client.reservation(UUID.randomUUID())).isInstanceOf(UpstreamUnavailableException.class);
            assertThat(connections.get()).as("JDK retry × our one retry, not a loop").isLessThanOrEqualTo(4);
        }
    }
}
