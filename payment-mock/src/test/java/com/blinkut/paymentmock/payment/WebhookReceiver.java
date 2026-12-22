package com.blinkut.paymentmock.payment;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A stand-in for checkout's webhook endpoint: records every delivery, answers with scripted statuses. */
final class WebhookReceiver implements AutoCloseable {

    record Delivery(String signature, String body) {}

    private final HttpServer server;
    private final List<Delivery> deliveries = new CopyOnWriteArrayList<>();
    private final Deque<Integer> scripted = new ArrayDeque<>();
    private volatile int defaultStatus = 200;

    WebhookReceiver() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            deliveries.add(new Delivery(exchange.getRequestHeaders().getFirst("X-Signature"), body));
            int status;
            synchronized (scripted) {
                status = scripted.isEmpty() ? defaultStatus : scripted.poll();
            }
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
    }

    URI url() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
    }

    /** The next deliveries get these statuses, in order; after that {@link #answerAlways}. */
    void script(Integer... statuses) {
        synchronized (scripted) {
            scripted.clear();
            scripted.addAll(List.of(statuses));
        }
    }

    void answerAlways(int status) {
        defaultStatus = status;
    }

    void reset() {
        deliveries.clear();
        script();
        answerAlways(200);
    }

    List<Delivery> deliveries() {
        return deliveries;
    }

    List<Delivery> deliveriesFor(String orderId) {
        return deliveries.stream().filter(d -> d.body().contains("\"orderId\":\"" + orderId + "\"")).toList();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
