package com.tomato.payment;

import java.math.BigDecimal;
import java.util.UUID;

/** The company that holds the money. */
public interface PaymentProvider {
    /**
     * Sends the money of an order back and returns the provider's reference. The order id is the idempotency
     * key: asking twice for the same order must move the money once. Throws if the provider cannot be reached.
     */
    String refund(UUID orderId, BigDecimal amount);
}
