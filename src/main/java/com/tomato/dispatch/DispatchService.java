package com.tomato.dispatch;

import com.tomato.common.Point;
import com.tomato.order.Order;
import com.tomato.order.OrderChanged;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import com.tomato.payment.RefundService;
import com.tomato.rider.LocationStore;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class DispatchService {
    private static final double BATCH_DROP_METERS = 1500;
    private static final double SURGE_BATCH_DROP_METERS = 3000;
    private static final int NEAREST_LIMIT = 300;

    private record Job(UUID orderId, int attempts, boolean tooLate) {}

    private record Pending(UUID id, OffsetDateTime expiresAt, boolean live) {}

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final OrderRepository orders;
    private final LocationStore locations;
    private final SurgeQueue surge;
    private final double radiusKm;
    private final double maxRadiusKm;
    private final int ttlSeconds;
    private final int giveUpMinutes;
    private final ApplicationEventPublisher events;
    private final RefundService refunds;

    public DispatchService(JdbcClient db, TransactionTemplate tx, OrderRepository orders, LocationStore locations, SurgeQueue surge,
                           @Value("${app.dispatch.radius-km}") double radiusKm,
                           @Value("${app.dispatch.max-radius-km}") double maxRadiusKm,
                           @Value("${app.dispatch.offer-ttl-seconds}") int ttlSeconds,
                           @Value("${app.dispatch.give-up-minutes}") int giveUpMinutes,
                           ApplicationEventPublisher events, RefundService refunds) {
        this.db = db;
        this.tx = tx;
        this.orders = orders;
        this.locations = locations;
        this.surge = surge;
        this.radiusKm = radiusKm;
        this.maxRadiusKm = maxRadiusKm;
        this.ttlSeconds = ttlSeconds;
        this.giveUpMinutes = giveUpMinutes;
        this.events = events;
        this.refunds = refunds;
    }

    /**
     * Does one piece of waiting work, each in its own transaction: first a rider who has just become
     * free, then the oldest due order. SKIP LOCKED lets several workers (or several servers) pull
     * from the same tables without ever getting the same row. Returns false when there is nothing to do.
     */
    public boolean runOne() {
        if (Boolean.TRUE.equals(tx.execute(status -> reuseFreedSlot()))) return true;

        AtomicReference<UUID> taken = new AtomicReference<>();
        try {
            return Boolean.TRUE.equals(tx.execute(status -> handleOldestDue(taken)));
        } catch (RuntimeException e) {
            // The rollback left this order at the head of the queue. Move it back, or it would be
            // picked again at once, every time, and nothing behind it would ever be dispatched.
            if (taken.get() != null) {
                db.sql("UPDATE dispatch_jobs SET run_at = clock_timestamp() + interval '10 seconds' WHERE order_id = ?")
                        .param(taken.get()).update();
            }
            throw e;
        }
    }

    /**
     * Gives a rider their space back and offers it to the order that has waited longest nearby.
     * Both happen in one transaction, so no other worker can hand the space to a newer order first.
     * The order is locked before the rider, as everywhere else.
     */
    private boolean reuseFreedSlot() {
        var rider = db.sql("""
                        DELETE FROM freed_slots WHERE id =
                          (SELECT id FROM freed_slots ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED)
                        RETURNING rider_id
                        """)
                .query(UUID.class).optional();
        if (rider.isEmpty()) return false;
        Optional<UUID> waiting = lockLongestWaitingNear(rider.get());
        // GREATEST: if a counter were ever wrong, failing here again and again would stop dispatch for everybody.
        db.sql("UPDATE riders SET active_orders = GREATEST(active_orders - 1, 0) WHERE user_id = ?").param(rider.get()).update();
        waiting.ifPresent(orderId -> offerTo(orderId, rider.get()));
        return true;
    }

    /**
     * Another worker may be trying this very order right now. Skipping it would let a newer order jump
     * ahead, so wait the few milliseconds until that worker is done, then look again.
     */
    private Optional<UUID> lockLongestWaitingNear(UUID riderId) {
        for (int i = 0; i < 5; i++) {
            Optional<UUID> oldest = surge.longestWaitingNear(riderId);
            if (oldest.isEmpty()) return oldest;
            db.sql("SELECT order_id FROM dispatch_jobs WHERE order_id = ? FOR UPDATE").param(oldest.get()).query(UUID.class).optional();
            orders.lock(oldest.get());
            if (surge.longestWaitingNear(riderId).equals(oldest)) return oldest;
        }
        return Optional.empty(); // very busy: the waiting orders try again by themselves within 5 s
    }

    private boolean handleOldestDue(AtomicReference<UUID> taken) {
        var job = db.sql("""
                        SELECT order_id, attempts, enqueued_at < clock_timestamp() - make_interval(mins => ?) AS too_late
                          FROM dispatch_jobs WHERE run_at <= clock_timestamp()
                         ORDER BY enqueued_at LIMIT 1 FOR UPDATE SKIP LOCKED
                        """)
                .param(giveUpMinutes)
                .query((rs, n) -> new Job(rs.getObject("order_id", UUID.class), rs.getInt("attempts"), rs.getBoolean("too_late")))
                .optional();
        if (job.isEmpty()) return false;
        taken.set(job.get().orderId());
        handle(job.get());
        return true;
    }

    private void handle(Job job) {
        Order order = orders.lock(job.orderId());
        if (order.status() != OrderStatus.READY || order.riderId() != null) {
            db.sql("DELETE FROM dispatch_jobs WHERE order_id = ?").param(order.id()).update();
            return;
        }

        var pending = db.sql("""
                        SELECT id, expires_at, expires_at > clock_timestamp() AS live FROM offers
                         WHERE order_id = ? AND status = 'PENDING' FOR NO KEY UPDATE
                        """)
                .param(order.id())
                .query((rs, n) -> new Pending(rs.getObject("id", UUID.class),
                        rs.getObject("expires_at", OffsetDateTime.class), rs.getBoolean("live")))
                .optional();
        if (pending.isPresent()) {
            if (pending.get().live()) {
                runAgainAt(order.id(), pending.get().expiresAt());
                return;
            }
            // Timed out: close it and move on to the next rider in the same pass.
            db.sql("UPDATE offers SET status = 'EXPIRED' WHERE id = ?").param(pending.get().id()).update();
        }

        if (job.tooLate()) {
            giveUp(order);
            return;
        }
        for (UUID riderId : candidates(order, job.attempts())) {
            if (offerTo(order.id(), riderId)) return;
        }
        // Nobody free right now: try again with a wider radius, backing off from 2 s to 5 s.
        // A freed rider does not wait for this timer (see reuseFreedSlot).
        db.sql("""
                UPDATE dispatch_jobs
                   SET attempts = attempts + 1,
                       run_at = clock_timestamp() + make_interval(secs => LEAST(2 + attempts / 10, 5))
                 WHERE order_id = ?
                """)
                .param(order.id()).update();
    }

    /** The food is cold by now. Cancelling tells the customer, and keeps dead orders from taking riders later. */
    private void giveUp(Order order) {
        db.sql("UPDATE orders SET status = 'CANCELLED', updated_at = now() WHERE id = ?").param(order.id()).update();
        db.sql("DELETE FROM dispatch_jobs WHERE order_id = ?").param(order.id()).update();
        if (order.paid()) refunds.owe(order);
        orders.addEvent(order.id(), OrderStatus.CANCELLED.name(), "no rider found in " + giveUpMinutes + " minutes");
        events.publishEvent(new OrderChanged(order.id(), null));
    }

    /** Who to ask, best first: riders already collecting nearby, then everybody else by distance. */
    private List<UUID> candidates(Order order, int attempts) {
        double radius = Math.min(maxRadiusKm, radiusKm * (1 + attempts / 5.0));
        List<UUID> nearest = locations.nearest(order.pickup(), radius, NEAREST_LIMIT);
        if (nearest.isEmpty()) return nearest;

        Set<UUID> free = withSpace(nearest);
        if (free.isEmpty()) return List.of();
        free.removeAll(alreadyAsked(order));
        Set<UUID> onTheWay = collectingNearby(order);

        List<UUID> ordered = new ArrayList<>();
        for (UUID id : nearest) if (free.contains(id) && onTheWay.contains(id)) ordered.add(id);
        for (UUID id : nearest) if (free.contains(id) && !onTheWay.contains(id)) ordered.add(id);
        return ordered;
    }

    /**
     * One query drops every full rider, so a busy evening does not mean locking each of them in turn.
     * This is only a filter; offerTo() checks again under the rider's row lock.
     */
    private Set<UUID> withSpace(List<UUID> riders) {
        return new HashSet<>(db.sql("""
                        SELECT r.user_id FROM riders r
                         WHERE r.user_id IN (:ids)
                           AND r.capacity > r.active_orders + (SELECT count(*) FROM offers f
                                WHERE f.rider_id = r.user_id AND f.status = 'PENDING' AND f.expires_at > clock_timestamp())
                        """)
                .param("ids", riders).query(UUID.class).list());
    }

    /**
     * A rider who was offered this order in the last 2 minutes is not asked again yet, and one it was
     * taken back from (CANCELLED) is never asked again.
     */
    private List<UUID> alreadyAsked(Order order) {
        return db.sql("""
                        SELECT rider_id FROM offers
                         WHERE order_id = ? AND (status = 'CANCELLED' OR created_at > clock_timestamp() - interval '2 minutes')
                        """)
                .param(order.id()).query(UUID.class).list();
    }

    /**
     * Batching: riders already collecting from this restaurant for a nearby address. In a surge the
     * detour allowed is larger, so that each trip carries more.
     */
    private Set<UUID> collectingNearby(Order order) {
        double detour = surge.active() ? SURGE_BATCH_DROP_METERS : BATCH_DROP_METERS;
        Set<UUID> riders = new HashSet<>();
        db.sql("SELECT rider_id, drop_lat, drop_lng FROM orders WHERE restaurant_id = ? AND status = 'READY' AND rider_id IS NOT NULL")
                .param(order.restaurantId())
                .query(row -> {
                    Point drop = new Point(row.getDouble("drop_lat"), row.getDouble("drop_lng"));
                    if (drop.metersTo(order.drop()) <= detour) riders.add(row.getObject("rider_id", UUID.class));
                });
        return riders;
    }

    /**
     * Locks the rider row, then counts load plus open offers. Another worker cannot be doing the
     * same for this rider, so a rider never holds more offers and orders than they can carry.
     */
    private boolean offerTo(UUID orderId, UUID riderId) {
        var free = db.sql("""
                        SELECT capacity - active_orders FROM riders
                         WHERE user_id = ? FOR NO KEY UPDATE SKIP LOCKED
                        """)
                .param(riderId).query(Integer.class).optional();
        if (free.isEmpty()) return false; // another worker is using this rider; take the next one
        long open = db.sql("SELECT count(*) FROM offers WHERE rider_id = ? AND status = 'PENDING' AND expires_at > clock_timestamp()")
                .param(riderId).query(Long.class).single();
        if (free.get() - open <= 0) return false;

        OffsetDateTime expiresAt = db.sql("""
                        INSERT INTO offers(id, order_id, rider_id, status, expires_at)
                        VALUES (?,?,?,'PENDING', clock_timestamp() + make_interval(secs => ?))
                        RETURNING expires_at
                        """)
                .params(UUID.randomUUID(), orderId, riderId, ttlSeconds)
                .query((rs, n) -> rs.getObject("expires_at", OffsetDateTime.class))
                .single();
        runAgainAt(orderId, expiresAt); // wake up when the offer times out
        return true;
    }

    private void runAgainAt(UUID orderId, OffsetDateTime at) {
        db.sql("UPDATE dispatch_jobs SET run_at = ? WHERE order_id = ?").params(at, orderId).update();
    }
}
