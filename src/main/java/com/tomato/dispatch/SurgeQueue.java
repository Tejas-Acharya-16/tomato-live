package com.tomato.dispatch;

import com.tomato.common.Point;
import com.tomato.rider.LocationStore;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * What happens when there are more orders than riders.
 *
 * <p>An order that finds no rider stays in the queue. The queue is served oldest first, a rider who
 * finishes a delivery is offered the longest-waiting order within reach, and once enough orders are
 * waiting ("surge") a rider may batch drops that are further apart.
 */
@Component
public class SurgeQueue {
    public record State(long waitingOrders, long onlineRiders, boolean surge) {}

    private static final int SURGE_AT = 5;
    private static final double KM_PER_DEGREE = 111.0;
    // Waiting = tried at least once, and nobody is being asked or has taken it.
    private static final String WAITING = """
            j.attempts > 0
              AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id = j.order_id AND f.status IN ('PENDING', 'ACCEPTED'))
            """;

    private final JdbcClient db;
    private final LocationStore locations;
    private final double reachKm;

    public SurgeQueue(JdbcClient db, LocationStore locations, @Value("${app.dispatch.max-radius-km}") double reachKm) {
        this.db = db;
        this.locations = locations;
        this.reachKm = reachKm;
    }

    public boolean active() {
        return waiting() >= SURGE_AT;
    }

    public State state() {
        long waiting = waiting();
        return new State(waiting, locations.onlineCount(), waiting >= SURGE_AT);
    }

    /** Orders that have waited for hours are a problem for operations, not a sign of demand right now. */
    private long waiting() {
        return db.sql("SELECT count(*) FROM dispatch_jobs j WHERE " + WAITING
                        + " AND j.enqueued_at > clock_timestamp() - interval '30 minutes'")
                .query(Long.class).single();
    }

    /**
     * The longest-waiting order this rider could collect, with its queue row and order row locked.
     * Only orders near the rider count, otherwise one unreachable order would be picked every time.
     * SKIP LOCKED: the caller already holds locks, so it must never wait here.
     */
    Optional<UUID> claimOldestNear(UUID riderId) {
        Point rider = locations.positionOf(riderId);
        if (rider == null) return Optional.empty(); // offline: there is nobody to offer anything to
        double latSpan = reachKm / KM_PER_DEGREE;
        double lngSpan = latSpan / Math.max(0.1, Math.cos(Math.toRadians(rider.lat())));
        return db.sql("SELECT j.order_id FROM dispatch_jobs j JOIN orders o ON o.id = j.order_id"
                        + " JOIN users r ON r.id = o.restaurant_id WHERE " + WAITING
                        + " AND o.status = 'READY' AND o.rider_id IS NULL"
                        + " AND r.lat BETWEEN ? AND ? AND r.lng BETWEEN ? AND ?"
                        + " AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id = j.order_id AND f.rider_id = ?"
                        + "                 AND f.created_at > clock_timestamp() - interval '2 minutes')"
                        + " ORDER BY j.enqueued_at LIMIT 1 FOR NO KEY UPDATE OF j, o SKIP LOCKED")
                .params(rider.lat() - latSpan, rider.lat() + latSpan, rider.lng() - lngSpan, rider.lng() + lngSpan, riderId)
                .query(UUID.class).optional();
    }
}
