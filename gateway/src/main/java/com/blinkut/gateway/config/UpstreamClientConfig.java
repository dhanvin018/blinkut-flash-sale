package com.blinkut.gateway.config;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The proxy's HTTP client to the services (DECISIONS #105, O22).
 *
 * <p>Measured 12-24 (local, 1000 users at once on one item): with the default JDK client every request in
 * the spike opened its own new connection to inventory; the gateway's calls took 1.4-2.1 s on average
 * while inventory answered in 0.2 s (p50), and opens slower than the 1 s connect timeout became 500s.
 * A <b>connection pool</b> (Apache HttpClient 5) keeps connections open and reuses them, and caps how
 * many exist per service: past the cap a request waits up to {@code pool-wait} for a free connection,
 * a bounded queue in front of each service (the waiting room inside inventory still sheds with 429).
 *
 * <p><b>No automatic retries, stated explicitly.</b> HttpClient 5's default client re-sends a request that
 * got 429 or 503 after its Retry-After (seen 12-24: a test's {@code RestClient.create()} picked it up and
 * its 30 flood requests all "succeeded", 0.7 s apart). A proxy must not do that: a 429 from the waiting
 * room is meant to reach the client (backpressure), and a hidden retry doubles the load exactly when a
 * service is shedding it. Guarded by {@code GatewayAuthTest.upstream429ReachesTheClientWithoutAHiddenRetry}.
 */
@Configuration(proxyBeanMethods = false)
class UpstreamClientConfig {

    @Bean
    ClientHttpRequestFactoryBuilder<?> upstreamClientFactory(
            @Value("${gateway.upstream.max-per-service:200}") int maxPerService,
            @Value("${gateway.upstream.pool-wait:PT2S}") Duration poolWait,
            @Value("${gateway.upstream.idle-evict:PT30S}") Duration idleEvict) {
        return ClientHttpRequestFactoryBuilder.httpComponents()
                .withHttpClientCustomizer(client -> client.disableAutomaticRetries())

                .withConnectionManagerCustomizer(pool -> pool
                        .setMaxConnPerRoute(maxPerService)
                        .setMaxConnTotal(maxPerService * 4))
                .withConnectionConfigCustomizer(conn -> conn
                        // A pooled connection idle this long is checked before reuse: a service that
                        // restarted closed it, and we'd otherwise send the request into a dead socket.
                        .setValidateAfterInactivity(Timeout.ofSeconds(2))
                        .setTimeToLive(idleEvict.toSeconds(), TimeUnit.SECONDS))
                .withDefaultRequestConfigCustomizer(req -> req
                        .setConnectionRequestTimeout(Timeout.of(poolWait)));
    }
}
