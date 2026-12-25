package com.tomato.payment;

import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Stands in for a real provider, like the brief's mock webhook. It moves no money. */
@Component
public class MockPaymentProvider implements PaymentProvider {
    @Override
    public String refund(UUID orderId, BigDecimal amount) {
        return "mock_refund_" + orderId;
    }
}
