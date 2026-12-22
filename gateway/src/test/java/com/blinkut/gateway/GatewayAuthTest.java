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
                "auth.jwt.secret=test-secret-test-secret-test-secret-42"})
class GatewayAuthTest {

    record Forwarded(String path, String userId, String body) {}

    record Resp(int status, String body) {}

    static final List<Forwarded> forwarded = new CopyOnWriteArrayList<>();
    static final HttpServer inventory = startFakeInventory();

    @DynamicPropertySource
    static void inventoryUrl(DynamicPropertyRegistry registry) {
        registry.add("services.inventory-url", () -> "http://localhost:" + inventory.getAddress().getPort());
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
        http = RestClient.create("http://localhost:" + port);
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
    void evalSetupValidatesInput() {
        assertThat(post("/api/eval/setup", null,
                "{\"store_id\":\"s1\",\"product_id\":\"p1\",\"stock\":5,\"users\":0}").status()).isEqualTo(400);
        assertThat(forwarded).isEmpty();
    }

    @Test
    void unknownRoutesAreDenied() {
        int status = http.get().uri("/actuator/env").exchange((req, res) -> res.getStatusCode().value());
        assertThat(status).isIn(401, 403);
    }

    // --- helpers -------------------------------------------------------------------------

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
            server.createContext("/", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                forwarded.add(new Forwarded(exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders().getFirst("X-User-Id"), body));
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
