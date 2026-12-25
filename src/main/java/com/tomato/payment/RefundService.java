package com.tomato.payment;

import com.tomato.order.Order;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import java.math.BigDecimal;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sends the money of cancelled orders back. The provider is asked at least once and always with the same
 * key, so together the money moves exactly once, also when a server dies in the middle.
 */
@Service
public class RefundService {
    public enum State { PENDING, SENT }

    private record Due(UUID orderId, BigDecimal amount) {}

    private static final Logger log = LoggerFactory.getLogger(RefundService.class);

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final OrderRepository orders;
    private final PaymentProvider provider;

    public RefundService(JdbcClient db, TransactionTemplate tx, OrderRepository orders, PaymentProvider provider) {
        this.db = db;
        this.tx = tx;
        this.orders = orders;
        this.provider = provider;
    }

    /** Must run in the transaction that cancels the order, or that marks a cancelled one as paid. */
    public void owe(Order order) {
        db.sql("INSERT INTO refunds(order_id, amount) VALUES (?,?) ON CONFLICT DO NOTHING")
                .params(order.id(), order.total()).update();
    }

    /** Null for an order that is owed nothing. */
    public State stateOf(Order order) {
        if (!order.paid() || order.status() != OrderStatus.CANCELLED) return null;
        boolean sent = db.sql("SELECT count(*) FROM refunds WHERE order_id = ? AND sent_at IS NOT NULL")
                .param(order.id()).query(Long.class).single() > 0;
        return sent ? State.SENT : State.PENDING;
    }

    /** Sends the refund that is due longest. Returns false when none is due. */
    public boolean sendOne() {
        // Claimed and committed before the provider is called: no lock is held while we wait for a stranger's
        // server. If this server dies now, or the call fails, the refund is due again in a minute, then in 2, 4, ...
        var claimed = db.sql("""
                        UPDATE refunds
                           SET attempts = attempts + 1,
                               run_at = clock_timestamp() + LEAST(interval '1 minute' * power(2, LEAST(attempts, 10)), interval '1 hour')
                         WHERE order_id = (SELECT order_id FROM refunds WHERE sent_at IS NULL AND run_at <= clock_timestamp()
                                            ORDER BY run_at LIMIT 1 FOR UPDATE SKIP LOCKED)
                        RETURNING order_id, amount
                        """)
                .query((rs, n) -> new Due(rs.getObject("order_id", UUID.class), rs.getBigDecimal("amount"))).optional();
        if (claimed.isEmpty()) return false;

        Due refund = claimed.get();
        String reference;
        try {
            reference = provider.refund(refund.orderId(), refund.amount());
        } catch (RuntimeException e) {
            log.warn("Refund for order {} failed and will be tried again: {}", refund.orderId(), e.getMessage());
            return true;
        }
        tx.executeWithoutResult(status -> {
            int first = db.sql("UPDATE refunds SET sent_at = clock_timestamp(), provider_ref = ? WHERE order_id = ? AND sent_at IS NULL")
                    .params(reference, refund.orderId()).update();
            if (first == 1) orders.addEvent(refund.orderId(), OrderStatus.CANCELLED.name(), "refund sent");
        });
        return true;
    }
}
