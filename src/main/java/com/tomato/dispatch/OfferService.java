package com.tomato.dispatch;

import com.tomato.common.ApiException;
import com.tomato.order.Order;
import com.tomato.order.OrderChanged;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OfferService {
    public record Offer(UUID offerId, UUID orderId, Instant expiresAt) {}

    private record Ref(UUID orderId, UUID riderId) {}

    private record State(String status, boolean live) {}

    private final JdbcClient db;
    private final OrderRepository orders;
    private final ApplicationEventPublisher events;

    public OfferService(JdbcClient db, OrderRepository orders, ApplicationEventPublisher events) {
        this.db = db;
        this.orders = orders;
        this.events = events;
    }

    public List<Offer> pendingFor(UUID riderId) {
        return db.sql("""
                        SELECT id, order_id, expires_at FROM offers
                         WHERE rider_id = ? AND status = 'PENDING' AND expires_at > clock_timestamp()
                         ORDER BY created_at
                        """)
                .param(riderId)
                .query((rs, n) -> new Offer(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    /**
     * Puts a ready order back in the queue when its rider never collected it (their phone died, say).
     * An operator decides this: a silent rider may simply be in a tunnel, two minutes from the food.
     */
    @Transactional
    public Order takeBack(UUID orderId) {
        Order order = orders.lock(orderId);
        if (order.status() != OrderStatus.READY || order.riderId() == null) {
            throw ApiException.conflict("NOT_REASSIGNABLE", "Only an assigned order that is not picked up yet can be reassigned");
        }
        db.sql("UPDATE offers SET status = 'CANCELLED' WHERE order_id = ? AND status = 'ACCEPTED'").param(orderId).update();
        db.sql("UPDATE orders SET rider_id = NULL, updated_at = now() WHERE id = ?").param(orderId).update();
        db.sql("INSERT INTO freed_slots(rider_id) VALUES (?)").param(order.riderId()).update();
        db.sql("INSERT INTO dispatch_jobs(order_id) VALUES (?) ON CONFLICT DO NOTHING").param(orderId).update();
        orders.addEvent(orderId, order.status().name(), "looking for another rider");
        events.publishEvent(new OrderChanged(orderId, order.riderId()));
        return orders.get(orderId);
    }

    /** Lock order is always order -> offer -> rider, the same everywhere, so transactions cannot deadlock. */
    @Transactional
    public Order accept(UUID riderId, UUID offerId) {
        Ref ref = db.sql("SELECT order_id, rider_id FROM offers WHERE id = ?").param(offerId)
                .query((rs, n) -> new Ref(rs.getObject("order_id", UUID.class), rs.getObject("rider_id", UUID.class)))
                .optional()
                .filter(r -> r.riderId().equals(riderId))
                .orElseThrow(() -> ApiException.notFound("Offer"));

        Order order = orders.lock(ref.orderId());
        // Read the offer again now that we hold the order lock. The database clock decides expiry.
        State offer = db.sql("""
                        SELECT status, expires_at > clock_timestamp() AS live FROM offers
                         WHERE id = ? FOR NO KEY UPDATE
                        """)
                .param(offerId)
                .query((rs, n) -> new State(rs.getString("status"), rs.getBoolean("live")))
                .single();

        if (offer.status().equals("ACCEPTED")) return order; // a retried accept is harmless
        if (!offer.status().equals("PENDING") || !offer.live()) {
            throw ApiException.conflict("OFFER_EXPIRED", "This offer is no longer open");
        }
        if (order.status() != OrderStatus.READY || order.riderId() != null) {
            throw ApiException.conflict("ORDER_UNAVAILABLE", "This order no longer needs a rider");
        }
        // Check and increment in one statement, so capacity cannot be exceeded by a parallel accept.
        int reserved = db.sql("UPDATE riders SET active_orders = active_orders + 1 WHERE user_id = ? AND active_orders < capacity")
                .param(riderId).update();
        if (reserved == 0) throw ApiException.conflict("AT_CAPACITY", "You are already carrying the maximum");

        db.sql("UPDATE orders SET rider_id = ?, updated_at = now() WHERE id = ?").params(riderId, order.id()).update();
        db.sql("UPDATE offers SET status = 'ACCEPTED' WHERE id = ?").param(offerId).update();
        orders.addEvent(order.id(), order.status().name(), "rider assigned");
        events.publishEvent(new OrderChanged(order.id(), riderId));
        return orders.get(order.id());
    }
}
