package com.blinkut.checkout;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Stand-ins for inventory ({@code GET /internal/reservations/{id}}) and payment-mock
 * ({@code POST /internal/payments}) on one local port, scripted per test.
 */
final class FakeUpstreams implements AutoCloseable {

    final Map<UUID, String> reservations = new ConcurrentHashMap<>();
    final List<String> paymentCreates = new CopyOnWriteArrayList<>();
    final List<UUID> reservationLookups = new CopyOnWriteArrayList<>();
    volatile boolean inventoryDown;
    volatile boolean paymentsDown;
    private final HttpServer server;

    FakeUpstreams() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/internal/reservations/", ex -> {
            UUID id = UUID.fromString(ex.getRequestURI().getPath().substring("/internal/reservations/".length()));
            reservationLookups.add(id);
            String json = reservations.get(id);
            int status = inventoryDown ? 500 : json == null ? 404 : 200;
            send(ex, status, status == 200 ? json : "{}");
        });
        server.createContext("/internal/payments", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (paymentsDown) {
                send(ex, 503, "{}");
                return;
            }
            paymentCreates.add(body);
            send(ex, 201, "{\"paymentId\":\"pay_" + UUID.randomUUID() + "\",\"status\":\"PENDING\"}");
        });
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Registers a reservation as inventory would report it. */
    UUID reservation(String user, int qty, String status, boolean live) {
        UUID id = UUID.randomUUID();
        reservations.put(id, """
                {"reservation_id":"%s","user_id":"%s","store_id":"s1","product_id":"p1","qty":%d,
                 "status":"%s","expires_at":"2026-12-23T10:05:00Z","live":%s}
                """.formatted(id, user, qty, status, live));
        return id;
    }

    void reset() {
        reservations.clear();
        paymentCreates.clear();
        reservationLookups.clear();
        inventoryDown = false;
        paymentsDown = false;
    }

    private static void send(com.sun.net.httpserver.HttpExchange ex, int status, String json) throws IOException {
        byte[] out = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, out.length);
        ex.getResponseBody().write(out);
        ex.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
