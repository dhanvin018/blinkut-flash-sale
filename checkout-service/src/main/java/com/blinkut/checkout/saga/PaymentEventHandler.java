package com.blinkut.checkout.saga;

import com.blinkut.checkout.webhook.PaymentEvent;

/**
 * Where the saga reacts to a payment (ADR 0003 step 2-3). Implementation: {@link OrderSaga}.
 *
 * <p>Called once per new event id, <b>inside the transaction that stored the event</b>: the dedupe row
 * and the state change commit together or not at all, so a duplicate webhook can never apply twice
 * and a crash can never lose one.
 */
public interface PaymentEventHandler {

    void onPaymentEvent(PaymentEvent event);
}
