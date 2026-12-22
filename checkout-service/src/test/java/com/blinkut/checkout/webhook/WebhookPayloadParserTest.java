package com.blinkut.checkout.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class WebhookPayloadParserTest {

    private final WebhookPayloadParser parser = new WebhookPayloadParser(JsonMapper.builder().build());

    @Test
    void readsOurCamelCaseBody() {
        assertThat(parse("{\"eventId\":\"evt_1\",\"type\":\"payment.succeeded\",\"paymentId\":\"pay_1\",\"orderId\":\"o1\",\"amount\":5}"))
                .isEqualTo(new WebhookPayloadParser.Parsed("evt_1", "o1", PaymentEvent.Outcome.SUCCEEDED, "pay_1"));
    }

    @Test
    void acceptsSnakeCaseAndOtherCommonShapes() {
        assertThat(parse("{\"event_id\":\"e\",\"order_id\":\"o1\",\"status\":\"FAILED\"}").outcome())
                .isEqualTo(PaymentEvent.Outcome.FAILED);
        assertThat(parse("{\"id\":\"e\",\"type\":\"payment_intent.succeeded\",\"data\":{\"object\":{\"order_id\":\"o1\"}}}"))
                .isEqualTo(new WebhookPayloadParser.Parsed("e", "o1", PaymentEvent.Outcome.SUCCEEDED, null));
        assertThat(parse("{\"orderId\":\"o1\",\"status\":\"success\"}").outcome()).isEqualTo(PaymentEvent.Outcome.SUCCEEDED);
    }

    @Test
    void derivesAnEventIdFromTheBodyWhenNoneIsSent() {
        WebhookPayloadParser.Parsed a = parse("{\"orderId\":\"o1\",\"status\":\"paid\"}");
        assertThat(a.eventId()).startsWith("sha256:");
        assertThat(parse("{\"orderId\":\"o1\",\"status\":\"paid\"}").eventId()).as("same body, same id").isEqualTo(a.eventId());
    }

    @Test
    void rejectsWhatItCannotRead() {
        for (String body : new String[] {"", "not json", "[1,2]", "{\"orderId\":\"o1\"}",
                "{\"type\":\"payment.succeeded\"}", "{\"orderId\":\"o1\",\"type\":\"payment.pending\"}"}) {
            assertThat(parser.parse(body.getBytes(StandardCharsets.UTF_8))).as(body).isEmpty();
        }
    }

    private WebhookPayloadParser.Parsed parse(String body) {
        return parser.parse(body.getBytes(StandardCharsets.UTF_8)).orElseThrow();
    }
}
