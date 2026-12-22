package com.blinkut.paymentmock.web;

import com.blinkut.paymentmock.payment.Payment;
import com.blinkut.paymentmock.payment.PaymentService;
import com.blinkut.paymentmock.payment.PaymentStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The provider's API, called only by checkout on the internal network (the gateway doesn't route
 * {@code /internal/**}; ADR 0001). Modelled on real providers: create is idempotent on the order id,
 * status is pollable (reconciliation), cancel and refund are idempotent.
 */
@RestController
@RequestMapping("/internal/payments")
public class PaymentController {

    private final PaymentService payments;

    public PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    /**
     * @param orderId restricted to id characters: it is echoed into the webhook JSON, which is built by hand
     * @param amount in minor units (paise)
     */
    public record CreatePayment(
            @NotNull @Pattern(regexp = "[A-Za-z0-9_-]{1,64}") String orderId,
            @Positive long amount) {}

    public record PaymentView(String paymentId, String orderId, long amount, PaymentStatus status, Instant createdAt) {
        static PaymentView of(Payment p) {
            return new PaymentView(p.paymentId(), p.orderId(), p.amount(), p.status(), p.createdAt());
        }
    }

    /** 201 for a new payment, 200 with the same payment for a retry, 422 for the same order with another amount. */
    @PostMapping
    public ResponseEntity<PaymentView> create(@Valid @RequestBody CreatePayment req) {
        PaymentService.Created c = payments.create(req.orderId(), req.amount());
        return ResponseEntity.status(c.isNew() ? HttpStatus.CREATED : HttpStatus.OK).body(PaymentView.of(c.payment()));
    }

    @GetMapping("/{paymentId}")
    public ResponseEntity<PaymentView> get(@PathVariable String paymentId) {
        return ResponseEntity.of(payments.byId(paymentId).map(PaymentView::of));
    }

    /** Reconciliation looks up by order id: checkout may have lost the payment id along with the webhook. */
    @GetMapping("/by-order/{orderId}")
    public ResponseEntity<PaymentView> byOrder(@PathVariable String orderId) {
        return ResponseEntity.of(payments.byOrder(orderId).map(PaymentView::of));
    }

    /** 200 when CANCELLED (now or before); 409 with the current status when the outcome won the race. */
    @PostMapping("/{paymentId}/cancel")
    public ResponseEntity<PaymentView> cancel(@PathVariable String paymentId) {
        return payments.byId(paymentId)
                .map(p -> withStatus(payments.cancel(p) == PaymentStatus.CANCELLED, p))
                .orElse(ResponseEntity.notFound().build());
    }

    /** 200 when REFUNDED (now or before); 409 with the current status when it never succeeded. */
    @PostMapping("/{paymentId}/refund")
    public ResponseEntity<PaymentView> refund(@PathVariable String paymentId) {
        return payments.byId(paymentId)
                .map(p -> withStatus(payments.refund(p) == PaymentStatus.REFUNDED, p))
                .orElse(ResponseEntity.notFound().build());
    }

    private static ResponseEntity<PaymentView> withStatus(boolean ok, Payment p) {
        return ResponseEntity.status(ok ? HttpStatus.OK : HttpStatus.CONFLICT).body(PaymentView.of(p));
    }

    @ExceptionHandler(PaymentService.AmountMismatchException.class)
    public ResponseEntity<Map<String, String>> amountMismatch(PaymentService.AmountMismatchException e) {
        return ResponseEntity.status(422).body(Map.of("error", e.getMessage()));
    }
}
