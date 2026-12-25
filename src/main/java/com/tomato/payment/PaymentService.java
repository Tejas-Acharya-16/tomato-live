package com.tomato.payment;

import com.tomato.common.ApiException;
import com.tomato.order.Order;
import com.tomato.order.OrderChanged;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** What a genuine payment event changes. */
@Service
public class PaymentService {
    private final JdbcClient db;
    private final OrderRepository orders;
    private final RefundService refunds;
    private final ApplicationEventPublisher events;

    public PaymentService(JdbcClient db, OrderRepository orders, RefundService refunds, ApplicationEventPublisher events) {
        this.db = db;
        this.orders = orders;
        this.refunds = refunds;
        this.events = events;
    }

    /**
     * Records the event and marks the order paid, both or neither. The event's id is a primary key, so a
     * repeated event inserts nothing. Returns false for such a repeat.
     */
    @Transactional
    public boolean confirm(String eventId, UUID orderId, BigDecimal amount) {
        int fresh = db.sql("INSERT INTO payment_events(id, order_id) VALUES (?,?) ON CONFLICT DO NOTHING")
                .params(eventId, orderId).update();
        if (fresh == 0) return false;

        Order order = orders.lock(orderId); // throwing here also rolls back the event row
        if (order.total().compareTo(amount) != 0) {
            throw ApiException.badRequest("AMOUNT_MISMATCH", "Amount does not equal the order total");
        }
        if (!order.paid()) {
            db.sql("UPDATE orders SET paid = TRUE, updated_at = now() WHERE id = ?").param(orderId).update();
            orders.addEvent(orderId, order.status().name(), "payment received");
            if (order.status() == OrderStatus.CANCELLED) refunds.owe(order); // cancelled while the customer was paying
            events.publishEvent(new OrderChanged(orderId, order.riderId()));
        }
        return true;
    }
}
