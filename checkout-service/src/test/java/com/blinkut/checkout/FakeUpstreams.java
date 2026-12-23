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
 * ({@code POST /internal/payments}, {@code GET .../by-order/{order}}, {@code POST .../{id}/cancel|refund})
 * on one local port, scripted per test.
 */
final class FakeUpstreams implements AutoCloseable {

    final Map<UUID, String> reservations = new ConcurrentHashMap<>();
    final List<String> paymentCreates = new CopyOnWriteArrayList<>();
    final List<UUID> reservationLookups = new CopyOnWriteArrayList<>();
    /** The provider's payment per order (payment id {@code pay-<order>}), for reconciliation, cancel, refund. */
    final Map<UUID, String> paymentStatus = new ConcurrentHashMap<>();
    final List<UUID> cancels = new CopyOnWriteArrayList<>();
    final List<UUID> refunds = new CopyOnWriteArrayList<>();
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
            String path = ex.getRequestURI().getPath();
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (paymentsDown) {
                send(ex, 503, "{}");
                return;
            }
            if (path.startsWith("/internal/payments/by-order/")) {
                UUID order = UUID.fromString(path.substring("/internal/payments/by-order/".length()));
                String st = paymentStatus.get(order);
                send(ex, st == null ? 404 : 200, st == null ? "{}" : payment(order, st));
                return;
            }
            if (path.endsWith("/cancel") || path.endsWith("/refund")) {
                String pid = path.substring("/internal/payments/".length(), path.lastIndexOf('/'));
                UUID order = UUID.fromString(pid.substring("pay-".length()));
                boolean cancel = path.endsWith("/cancel");
                (cancel ? cancels : refunds).add(order);
                String st = paymentStatus.computeIfPresent(order, (k, v) ->
                        cancel && v.equals("PENDING") ? "CANCELLED" : !cancel && v.equals("SUCCEEDED") ? "REFUNDED" : v);
                if (st == null) {
                    send(ex, 404, "{}");
                    return;
                }
                boolean ok = st.equals(cancel ? "CANCELLED" : "REFUNDED");
                send(ex, ok ? 200 : 409, payment(order, st));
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

    static String paymentId(UUID order) {
        return "pay-" + order;
    }

    private static String payment(UUID order, String status) {
        return "{\"paymentId\":\"" + paymentId(order) + "\",\"status\":\"" + status + "\"}";
    }

    void reset() {
        reservations.clear();
        paymentCreates.clear();
        reservationLookups.clear();
        paymentStatus.clear();
        cancels.clear();
        refunds.clear();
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
