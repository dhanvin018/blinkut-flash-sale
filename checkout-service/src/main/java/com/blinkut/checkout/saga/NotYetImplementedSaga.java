package com.blinkut.checkout.saga;

import com.blinkut.checkout.webhook.PaymentEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Placeholder until Dhanvin's saga exists (item 6): leaves the event stored and unprocessed
 * ({@code processed_at IS NULL}), so nothing is lost; the saga can process the backlog when it lands.
 * Delete this class when the real {@link PaymentEventHandler} lands (only one bean may exist).
 */
@Component
public class NotYetImplementedSaga implements PaymentEventHandler {

    private static final Logger log = LoggerFactory.getLogger(NotYetImplementedSaga.class);

    @Override
    public void onPaymentEvent(PaymentEvent event) {
        log.warn("payment event stored, saga not implemented yet event={} order={} outcome={}",
                event.eventId(), event.orderId(), event.outcome());
    }
}
