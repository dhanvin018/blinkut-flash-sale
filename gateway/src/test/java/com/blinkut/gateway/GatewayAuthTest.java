package com.blinkut.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.gateway.auth.TokenIssuer;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

/**
 * The client ↔ system auth boundary (ADR 0001 D2), with a fake inventory service that records what
 * the gateway forwards. The key property: downstream sees X-User-Id = the token's subject, never a
 * value the client chose.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"eval.hooks.enabled=true",
                "auth.jwt.secret=test-secret-test-secret-test-secret-42",
                "spring.http.clients.read-timeout=1s"})
class GatewayAuthTest {

    record Forwarded(String method, String path, String userId, String body, String signature, String idemKey) {}

    record Resp(int status, String body) {}

    static final List<Forwarded> forwarded = new CopyOnWriteArrayList<>();
    static final HttpServer inventory = startFakeInventory();

    @DynamicPropertySource
    static void inventoryUrl(DynamicPropertyRegistry registry) {
        registry.add("services.inventory-url", () -> "http://localhost:" + inventory.getAddress().getPort());
        // The same recorder stands in for checkout: tests assert on the forwarded path.
        registry.add("services.checkout-url", () -> "http://localhost:" + inventory.getAddress().getPort());
        registry.add("services.catalog-url", () -> "http://localhost:" + inventory.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        inventory.stop(0);
    }

    @LocalServerPort int port;
    @Autowired TokenIssuer tokens;
    RestClient http;

    @BeforeEach
    void setUp() {
        // The JDK client, not RestClient.create()'s pick: with httpclient5 on the classpath that would be
        // Apache's default client, which silently retries 429s after Retry-After (the test must see them).
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory()).build();
        forwarded.clear();
    }

    @Test
    void reserveWithoutTokenIs401AndNeverForwarded() {
        assertThat(reserve(null, null).status()).isEqualTo(401);
        assertThat(forwarded).isEmpty();
    }

    @Test
    void tokenSignedWithAnotherKeyIs401() throws Exception {
        assertThat(reserve(forge("someone", "another-secret-another-secret-another!!"), null).status()).isEqualTo(401);
        assertThat(reserve("not-a-jwt", null).status()).isEqualTo(401);
        assertThat(forwarded).isEmpty();
    }

    @Test
    void userIdComesFromTheTokenNotFromTheClient() {
        Resp resp = reserve(tokens.issue("alice"), "mallory");

        assertThat(resp.status()).isEqualTo(201);
        assertThat(forwarded).singleElement().satisfies(f -> {
            assertThat(f.path()).isEqualTo("/api/cart/reserve");
            assertThat(f.userId()).isEqualTo("alice");
            assertThat(f.body()).contains("\"qty\":1");
        });
    }

    @Test
    void evalSetupSeedsStockAndReturnsWorkingTokens() {
        Resp setup = post("/api/eval/setup", null,
                "{\"store_id\":\"s1\",\"product_id\":\"p1\",\"stock\":5,\"users\":3}");

        assertThat(setup.status()).isEqualTo(200);
        assertThat(forwarded).singleElement().satisfies(f -> {
            assertThat(f.path()).isEqualTo("/internal/eval/seed");
            assertThat(f.body()).contains("\"stock\":5", "\"store_id\":\"s1\"");
        });

        Matcher m = Pattern.compile("\"id\":\"([^\"]+)\",\"token\":\"([^\"]+)\"").matcher(setup.body());
        int users = 0;
        String firstId = null, firstToken = null;
        while (m.find()) {
            users++;
            if (firstId == null) { firstId = m.group(1); firstToken = m.group(2); }
        }
        assertThat(users).isEqualTo(3);

        forwarded.clear();
        assertThat(reserve(firstToken, null).status()).isEqualTo(201);
        assertThat(forwarded.getFirst().userId()).isEqualTo(firstId);
    }

    @Test
    void reserveNearestNeedsATokenAndCarriesTheUser() {
        String body = "{\"product_id\":\"p1\",\"qty\":1,\"lat\":12.9,\"lng\":77.6}";
        assertThat(post("/api/cart/reserve-nearest", null, body).status()).isEqualTo(401);
        assertThat(forwarded).isEmpty();

        assertThat(post("/api/cart/reserve-nearest", tokens.issue("alice"), body).status()).isEqualTo(201);
        assertThat(forwarded).singleElement().satisfies(f -> {
            assertThat(f.path()).isEqualTo("/api/cart/reserve-nearest");
            assertThat(f.userId()).isEqualTo("alice");
        });
    }

    @Test
    void evalStoresForwardsLocationsAndValidatesThem() {
        assertThat(post("/api/eval/stores", null,
                "{\"stores\":[{\"store_id\":\"s1\",\"lat\":95,\"lng\":77.6}]}").status()).isEqualTo(400);
        assertThat(forwarded).isEmpty();

        assertThat(post("/api/eval/stores", null,
                "{\"stores\":[{\"store_id\":\"s1\",\"lat\":12.9,\"lng\":77.6}]}").status()).isEqualTo(204);
        assertThat(forwarded).singleElement().satisfies(f -> {
            assertThat(f.path()).isEqualTo("/internal/eval/stores");
            assertThat(f.body()).contains("\"store_id\":\"s1\"", "\"lat\":12.9");
        });
    }

    @Test
    void evalSetupValidatesInput() {
        assertThat(post("/api/eval/setup", null,
                "{\"store_id\":\"s1\",\"product_id\":\"p1\",\"stock\":5,\"users\":0}").status()).isEqualTo(400);
        assertThat(forwarded).isEmpty();
    }

    @Test
    void checkoutAndOrdersNeedATokenAndCarryTheUserAndIdempotencyKey() {
        assertThat(checkout(null).status()).isEqualTo(401);
        int anonymousGet = http.get().uri("/api/orders/abc").exchange((q, r) -> r.getStatusCode().value());
        assertThat(anonymousGet).isEqualTo(401);
        assertThat(forwarded).isEmpty();

        assertThat(checkout(tokens.issue("alice")).status()).isEqualTo(201);
        int get = http.get().uri("/api/orders/abc").headers(h -> h.setBearerAuth(tokens.issue("alice")))
                .exchange((q, r) -> r.getStatusCode().value());
        assertThat(get).isEqualTo(201); // whatever the fake answers: forwarded, not blocked
        assertThat(forwarded).hasSize(2);
        assertThat(forwarded.get(0)).satisfies(f -> {
            assertThat(f.path()).isEqualTo("/api/checkout");
            assertThat(f.userId()).isEqualTo("alice");
            assertThat(f.idemKey()).isEqualTo("key-1");
        });
        assertThat(forwarded.get(1)).satisfies(f -> {
            assertThat(f.method()).isEqualTo("GET");
            assertThat(f.path()).isEqualTo("/api/orders/abc");
            assertThat(f.userId()).isEqualTo("alice");
        });
    }

    @Test
    void webhookNeedsNoTokenKeepsTheRawBodyAndSignatureAndDropsASpoofedUser() {
        String raw = "{ \"orderId\" : \"o1\",\n  \"type\":\"payment.succeeded\" }"; // odd spacing on purpose
        int status = http.post().uri("/api/payments/webhook")
                .headers(h -> {
                    h.set("X-Signature", "t=1,v1=abc");
                    h.set("X-User-Id", "mallory");
                })
                .contentType(MediaType.APPLICATION_JSON).body(raw)
                .exchange((q, r) -> r.getStatusCode().value());

        assertThat(status).isEqualTo(201); // the fake's answer: forwarded without a token
        assertThat(forwarded).singleElement().satisfies(f -> {
            assertThat(f.path()).isEqualTo("/api/payments/webhook");
            assertThat(f.body()).as("byte-for-byte, or the HMAC breaks").isEqualTo(raw);
            assertThat(f.signature()).isEqualTo("t=1,v1=abc");
            assertThat(f.userId()).isNull();
        });
    }

    @Test
    void catalogIsPublicReadOnlyAndDropsASpoofedUser() {
        int status = http.get().uri("/api/stores/s1/products").header("X-User-Id", "mallory")
                .exchange((q, r) -> r.getStatusCode().value());
        assertThat(status).isEqualTo(201); // the fake's answer: forwarded without a token
        assertThat(forwarded).singleElement().satisfies(f -> {
            assertThat(f.path()).isEqualTo("/api/stores/s1/products");
            assertThat(f.userId()).isNull();
        });
        int write = http.post().uri("/api/stores/s1/products").exchange((q, r) -> r.getStatusCode().value());
        assertThat(write).as("no token, not a public route").isEqualTo(401);
    }

    @Test
    void oneUserFloodingReserveGets429WithRetryAfterOthersDoNot() {
        String flooder = tokens.issue("flooder");
        int ok = 0;
        int limited = 0;
        String retryAfter = null;
        // 30 requests: a slow runner refills 5 tokens/s, so it would need > 4 s to never hit the limit.
        for (int i = 0; i < 30; i++) {
            var r = http.post().uri("/api/cart/reserve").headers(h -> h.setBearerAuth(flooder))
                    .contentType(MediaType.APPLICATION_JSON).body("{}")
                    .exchange((q, res) -> new Object[] {res.getStatusCode().value(),
                            res.getHeaders().getFirst("Retry-After")});
            if ((int) r[0] == 429) {
                limited++;
                retryAfter = (String) r[1];
            } else {
                ok++;
            }
        }
        assertThat(ok).as("at least the burst of 10, plus whatever refilled meanwhile").isBetween(10, 29);
        assertThat(limited).isPositive();
        assertThat(Integer.parseInt(retryAfter)).isGreaterThanOrEqualTo(1);
        assertThat(forwarded).hasSize(ok);
        assertThat(reserve(tokens.issue("someone-else"), null).status()).isEqualTo(201);
    }

    @Test
    void upstream429ReachesTheClientWithoutAHiddenRetry() {
        // DECISIONS #105: the pooled client must not re-send a shed request (Apache's default would,
        // after Retry-After), or shedding doubles the load it is meant to remove.
        long start = System.nanoTime();
        var r = http.post().uri("/api/cart/reserve").headers(h -> h.setBearerAuth(tokens.issue("shed-me")))
                .contentType(MediaType.APPLICATION_JSON).body("{\"shed\":true}")
                .exchange((q, res) -> new Object[] {res.getStatusCode().value(), res.getHeaders().getFirst("Retry-After")});
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertThat(r[0]).isEqualTo(429);
        assertThat(r[1]).isEqualTo("1");
        assertThat(forwarded.stream().filter(f -> f.body().contains("shed")).count()).as("sent upstream once").isEqualTo(1);
        assertThat(ms).as("no wait for Retry-After inside the gateway").isLessThan(900);
    }

    @Test
    void hungUpstreamFailsFastInsteadOfHanging() {
        long start = System.nanoTime();
        int status = http.get().uri("/api/orders/slow").headers(h -> h.setBearerAuth(tokens.issue("alice")))
                .exchange((q, r) -> r.getStatusCode().value());
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertThat(status).isGreaterThanOrEqualTo(500);
        assertThat(ms).as("read timeout 1 s, upstream takes 3 s").isLessThan(2500);
    }

    @Test
    void unknownRoutesAreDenied() {
        int status = http.get().uri("/actuator/env").exchange((req, res) -> res.getStatusCode().value());
        assertThat(status).isIn(401, 403);
    }

    // --- helpers -------------------------------------------------------------------------

    private Resp checkout(String token) {
        return http.post().uri("/api/checkout")
                .headers(h -> {
                    if (token != null) h.setBearerAuth(token);
                    h.set("Idempotency-Key", "key-1");
                })
                .contentType(MediaType.APPLICATION_JSON).body("{\"reservation_id\":\"r1\"}")
                .exchange((req, res) -> new Resp(res.getStatusCode().value(), ""));
    }

    private Resp reserve(String token, String spoofedUserId) {
        return post("/api/cart/reserve", token, "{\"store_id\":\"s1\",\"product_id\":\"p1\",\"qty\":1}",
                spoofedUserId);
    }

    private Resp post(String path, String token, String json) {
        return post(path, token, json, null);
    }

    private Resp post(String path, String token, String json, String spoofedUserId) {
        return http.post().uri(path)
                .headers(h -> {
                    if (token != null) h.setBearerAuth(token);
                    if (spoofedUserId != null) h.set("X-User-Id", spoofedUserId);
                })
                .contentType(MediaType.APPLICATION_JSON).body(json)
                .exchange((req, res) -> new Resp(res.getStatusCode().value(),
                        new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)));
    }

    /** A well-formed token from our issuer name but signed with a different key. */
    private static String forge(String subject, String key) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                .issuer("blinkut-gateway").subject(subject)
                .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
        jwt.sign(new MACSigner(key.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    private static HttpServer startFakeInventory() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/", exchange -> {
                // Recorded on arrival: after the sleep below it would land in the next test's list.
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                var h = exchange.getRequestHeaders();
                forwarded.add(new Forwarded(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        h.getFirst("X-User-Id"), body, h.getFirst("X-Signature"), h.getFirst("Idempotency-Key")));
                if (exchange.getRequestURI().getPath().equals("/api/orders/slow")) {
                    try {
                        Thread.sleep(3000); // a hung upstream
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (body.contains("\"shed\"")) { // inventory's waiting room is full
                    exchange.getResponseHeaders().set("Retry-After", "1");
                    exchange.sendResponseHeaders(429, -1);
                    exchange.close();
                    return;
                }
                boolean seed = exchange.getRequestURI().getPath().equals("/internal/eval/seed");
                byte[] out = seed ? new byte[0]
                        : "{\"reservation_id\":\"00000000-0000-0000-0000-000000000001\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(seed ? 204 : 201, seed ? -1 : out.length);
                if (!seed) exchange.getResponseBody().write(out);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
