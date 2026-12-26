package com.tomato.order;

import com.tomato.auth.Role;
import com.tomato.common.ApiException;
import com.tomato.common.Point;
import io.swagger.v3.oas.annotations.media.Schema;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OrderRepository {
    public record Event(String status, @Schema(nullable = true) String note, Instant at) {}

    private static final String SELECT = """
            SELECT o.*, r.lat AS pickup_lat, r.lng AS pickup_lng
              FROM orders o JOIN users r ON r.id = o.restaurant_id
            """;

    private final JdbcClient db;

    public OrderRepository(JdbcClient db) {
        this.db = db;
    }

    public Order get(UUID id) {
        return db.sql(SELECT + " WHERE o.id = ?").param(id).query(OrderRepository::map).optional()
                .orElseThrow(() -> ApiException.notFound("Order"));
    }

    /** Copies the ids once: the caller's set may change while the query is built. One array also has no limit of 65,535. */
    public List<Order> all(Collection<UUID> ids) {
        String[] copy = ids.stream().map(UUID::toString).toArray(String[]::new);
        if (copy.length == 0) return List.of();
        return db.sql(SELECT + " WHERE o.id = ANY(?::uuid[])").param(copy).query(OrderRepository::map).list();
    }

    /** Everything this rider still has to collect or deliver. */
    public List<Order> carriedBy(UUID riderId) {
        return db.sql(SELECT + " WHERE o.rider_id = ? AND o.status IN ('READY','PICKED_UP')")
                .param(riderId).query(OrderRepository::map).list();
    }

    /** The median of this kitchen's last 20 orders, or empty while there are fewer than 5 to learn from. */
    public Optional<Long> usualCookingSeconds(UUID restaurantId) {
        return db.sql("""
                        SELECT round(percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM ready.at - accepted.at)))::bigint
                          FROM (SELECT id FROM orders WHERE restaurant_id = ? AND status IN ('READY','PICKED_UP','DELIVERED')
                                 ORDER BY created_at DESC LIMIT 20) recent
                          JOIN order_events accepted ON accepted.order_id = recent.id AND accepted.status = 'ACCEPTED' AND accepted.note IS NULL
                          JOIN order_events ready    ON ready.order_id    = recent.id AND ready.status = 'READY' AND ready.note IS NULL
                        HAVING count(*) >= 5
                        """)
                .param(restaurantId).query(Long.class).optional();
    }

    /** Row lock held until the transaction ends. Every writer of an order goes through this first. */
    public Order lock(UUID id) {
        return db.sql(SELECT + " WHERE o.id = ? FOR NO KEY UPDATE OF o").param(id).query(OrderRepository::map).optional()
                .orElseThrow(() -> ApiException.notFound("Order"));
    }

    public Optional<Order> findByKey(UUID customerId, String key) {
        return db.sql(SELECT + " WHERE o.customer_id = ? AND o.idempotency_key = ?")
                .params(customerId, key).query(OrderRepository::map).optional();
    }

    /** The caller's column is chosen here and never comes from the request. */
    public List<Order> page(Role role, UUID userId, OrderStatus status, UUID before, int limit) {
        String mine = switch (role) {
            case CUSTOMER -> "o.customer_id = :me";
            case RESTAURANT -> "o.restaurant_id = :me";
            case RIDER -> "o.rider_id = :me";
            case ADMIN -> "TRUE";
        };
        var query = db.sql(SELECT + " WHERE " + mine
                        // Written into the text (it is our enum, never user input): with a parameter PostgreSQL settles on one
                        // plan for every status, which cannot use the small index of open orders. 1.9 s on a million orders.
                        + (status == null ? "" : " AND o.status = '" + status.name() + "'")
                        // Continues after an order instead of skipping rows, so new orders do not shift the pages.
                        + (before == null ? "" : " AND (o.created_at, o.id) < (SELECT created_at, id FROM orders WHERE id = :before)")
                        + " ORDER BY o.created_at DESC, o.id DESC LIMIT :limit")
                .param("limit", limit);
        if (role != Role.ADMIN) query = query.param("me", userId);
        if (before != null) query = query.param("before", before);
        return query.query(OrderRepository::map).list();
    }

    public Optional<Order> latestFor(UUID customerId) {
        return db.sql(SELECT + " WHERE o.customer_id = ? ORDER BY o.created_at DESC LIMIT 1")
                .param(customerId).query(OrderRepository::map).optional();
    }

    public List<Order> unfinished(int limit) {
        return db.sql(SELECT + " WHERE o.status NOT IN ('DELIVERED','CANCELLED') ORDER BY o.created_at LIMIT ?")
                .param(limit).query(OrderRepository::map).list();
    }

    public void addEvent(UUID orderId, String status, String note) {
        db.sql("INSERT INTO order_events(order_id, status, note) VALUES (?,?,?)")
                .params(orderId, status, note).update();
    }

    public List<Event> events(UUID orderId) {
        return db.sql("SELECT status, note, at FROM order_events WHERE order_id = ? ORDER BY id")
                .param(orderId)
                .query((rs, n) -> new Event(rs.getString("status"), rs.getString("note"),
                        rs.getObject("at", OffsetDateTime.class).toInstant()))
                .list();
    }

    /** Timelines of many orders in one query. */
    public Map<UUID, List<Event>> eventsOf(List<UUID> orderIds) {
        Map<UUID, List<Event>> byOrder = new HashMap<>();
        if (orderIds.isEmpty()) return byOrder;
        db.sql("SELECT order_id, status, note, at FROM order_events WHERE order_id IN (:ids) ORDER BY id")
                .param("ids", orderIds)
                .query(rs -> {
                    byOrder.computeIfAbsent(rs.getObject("order_id", UUID.class), id -> new ArrayList<>())
                            .add(new Event(rs.getString("status"), rs.getString("note"),
                                    rs.getObject("at", OffsetDateTime.class).toInstant()));
                });
        return byOrder;
    }

    private static Order map(ResultSet rs, int row) throws SQLException {
        Double pickupLat = rs.getObject("pickup_lat", Double.class);
        Point drop = new Point(rs.getDouble("drop_lat"), rs.getDouble("drop_lng"));
        Point pickup = pickupLat == null ? drop : new Point(pickupLat, rs.getDouble("pickup_lng"));
        return new Order(rs.getObject("id", UUID.class), rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class), rs.getObject("rider_id", UUID.class),
                OrderStatus.valueOf(rs.getString("status")), rs.getBoolean("paid"), rs.getBigDecimal("total"),
                rs.getString("items"), drop, pickup, rs.getString("request_hash"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
