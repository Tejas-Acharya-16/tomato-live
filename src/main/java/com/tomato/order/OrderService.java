package com.tomato.order;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.common.ApiException;
import com.tomato.common.Point;
import com.tomato.payment.RefundService;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderService {
    public record Item(@Schema(nullable = true) @Size(max = 200) String name,
                       @JsonAlias({"quantity", "count"})
                       @Schema(nullable = true, minimum = "1", maximum = "100", description = "Default 1") Integer qty,
                       @JsonAlias({"unit_price", "unitPrice"})
                       @Schema(nullable = true, minimum = "0", maximum = "1000000",
                               description = "There is no menu service, so the client sends it. Default 100") BigDecimal price) {}

    /** Other common spellings are accepted, so a client that sends camelCase is not rejected. */
    @Schema(example = """
            {"restaurant_id": "3fa85f64-5717-4562-b3fc-2c963f66afa6",
             "items": [{"name": "Masala dosa", "qty": 2, "price": 90}],
             "drop": {"lat": 12.9606, "lng": 77.6386}}""")
    public record NewOrder(@JsonAlias({"restaurantId", "restaurant"}) @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID restaurantId,
                           @Valid @Size(max = 100) List<Item> items,
                           @JsonAlias({"amount", "total_amount", "totalAmount"})
                           @Schema(description = "Used only when no item has a price") BigDecimal total,
                           @JsonAlias({"drop_location", "dropLocation", "delivery_location", "deliveryLocation",
                                   "dropoff", "drop_off", "dropoff_location", "dropoffLocation"})
                           @Schema(description = "Default: the customer's own location")
                           @Valid Point drop) {}

    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1000000");
    private static final BigDecimal DEFAULT_PRICE = new BigDecimal("100");

    public record Created(Order order, boolean fresh) {}

    private final OrderRepository orders;
    private final JdbcClient db;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;
    private final RefundService refunds;

    public OrderService(OrderRepository orders, JdbcClient db, ObjectMapper json, ApplicationEventPublisher events,
                        RefundService refunds) {
        this.orders = orders;
        this.db = db;
        this.json = json;
        this.events = events;
        this.refunds = refunds;
    }

    /**
     * Idempotent create. The UNIQUE(customer_id, idempotency_key) constraint decides the winner,
     * so two identical requests arriving at once still produce one order.
     */
    @Transactional
    public Created create(AuthUser user, String key, NewOrder body) {
        user.require(Role.CUSTOMER);
        if (key == null || key.isBlank() || key.length() > 200) {
            throw ApiException.badRequest("IDEMPOTENCY_KEY_REQUIRED", "Send an Idempotency-Key header (1-200 characters)");
        }
        if (body.restaurantId() == null) throw ApiException.badRequest("VALIDATION_FAILED", "restaurant_id is required");

        BigDecimal total = totalOf(body);
        String hash = hash(body);
        var existing = orders.findByKey(user.id(), key);
        if (existing.isPresent()) return replay(existing.get(), hash);

        long restaurants = db.sql("SELECT count(*) FROM users WHERE id = ? AND role = 'RESTAURANT'")
                .param(body.restaurantId()).query(Long.class).single();
        if (restaurants == 0) throw ApiException.notFound("Restaurant");

        Point drop = body.drop() != null ? body.drop() : homeOf(user.id());
        UUID id = UUID.randomUUID();
        int inserted = db.sql("""
                        INSERT INTO orders(id, customer_id, restaurant_id, status, total, items, drop_lat, drop_lng,
                                           idempotency_key, request_hash)
                        VALUES (?,?,?,'PLACED',?, cast(? AS jsonb), ?,?,?,?)
                        ON CONFLICT (customer_id, idempotency_key) DO NOTHING
                        """)
                .params(id, user.id(), body.restaurantId(), total, write(body.items() == null ? List.of() : body.items()),
                        drop.lat(), drop.lng(), key, hash)
                .update();
        if (inserted == 0) return replay(orders.findByKey(user.id(), key).orElseThrow(), hash);

        orders.addEvent(id, "PLACED", null);
        return new Created(orders.get(id), true);
    }

    private Created replay(Order order, String hash) {
        if (!order.requestHash().equals(hash)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used with a different body");
        }
        return new Created(order, false);
    }

    @Transactional
    public Order changeStatus(AuthUser user, UUID orderId, OrderStatus next) {
        Order order = orders.lock(orderId);
        authorize(user, order, next);
        if (!order.status().canMoveTo(next)) {
            throw ApiException.conflict("INVALID_TRANSITION", "Cannot move from " + order.status() + " to " + next);
        }
        if (next == OrderStatus.ACCEPTED && !order.paid()) {
            throw ApiException.conflict("PAYMENT_REQUIRED", "The order cannot be accepted before payment succeeds");
        }
        if (next == OrderStatus.PICKED_UP && order.riderId() == null) {
            throw ApiException.conflict("NO_RIDER", "No rider is assigned yet");
        }

        db.sql("UPDATE orders SET status = ?, updated_at = now() WHERE id = ?").params(next.name(), orderId).update();
        orders.addEvent(orderId, next.name(), null);

        if (next == OrderStatus.READY) {
            // Enqueue in the same transaction. The dispatch worker picks it up after commit.
            db.sql("INSERT INTO dispatch_jobs(order_id) VALUES (?) ON CONFLICT DO NOTHING").param(orderId).update();
        }
        if (next == OrderStatus.CANCELLED) {
            if (order.paid()) refunds.owe(order);
            db.sql("UPDATE offers SET status = 'CANCELLED' WHERE order_id = ? AND status = 'PENDING'")
                    .param(orderId).update();
        }
        if (next.isFinal() && order.riderId() != null) {
            // The worker gives the space back and offers it on. Dispatch never runs inside a request.
            db.sql("INSERT INTO freed_slots(rider_id) VALUES (?)").param(order.riderId()).update();
        }
        events.publishEvent(new OrderChanged(orderId, order.riderId()));
        return orders.get(orderId);
    }

    private void authorize(AuthUser user, Order order, OrderStatus next) {
        if (user.role() == Role.ADMIN) return;
        boolean allowed = switch (next) {
            case ACCEPTED, READY -> owns(user, Role.RESTAURANT, order.restaurantId());
            case PICKED_UP, DELIVERED -> owns(user, Role.RIDER, order.riderId());
            // A customer may cancel only before the restaurant accepts.
            case CANCELLED -> owns(user, Role.RESTAURANT, order.restaurantId())
                    || (owns(user, Role.CUSTOMER, order.customerId()) && order.status() == OrderStatus.PLACED);
            case PLACED -> false;
        };
        if (!allowed) throw ApiException.forbidden();
    }

    private static boolean owns(AuthUser user, Role role, UUID ownerId) {
        return user.role() == role && user.id().equals(ownerId);
    }

    /** Newest first, only orders the caller is part of; an admin sees all. {@code before} is the last id of the page before. */
    public List<Order> list(AuthUser user, OrderStatus status, UUID before, int limit) {
        if (limit < 1 || limit > 100) throw invalid("limit must be between 1 and 100");
        return orders.page(user.role(), user.id(), status, before, limit);
    }

    /** Reading an order is limited to the people involved in it. */
    public Order visibleTo(AuthUser user, UUID orderId) {
        Order order = orders.get(orderId);
        boolean involved = user.role() == Role.ADMIN
                || owns(user, Role.CUSTOMER, order.customerId())
                || owns(user, Role.RESTAURANT, order.restaurantId())
                || owns(user, Role.RIDER, order.riderId());
        if (!involved) throw ApiException.notFound("Order"); // do not reveal that it exists
        return order;
    }

    private BigDecimal totalOf(NewOrder body) {
        BigDecimal total = BigDecimal.ZERO;
        if (body.items() != null) {
            for (Item item : body.items()) {
                if (item == null) continue;
                BigDecimal price = item.price() != null ? item.price() : body.total() == null ? DEFAULT_PRICE : BigDecimal.ZERO;
                int qty = item.qty() == null ? 1 : item.qty();
                if (qty < 1 || qty > 100) throw invalid("qty must be between 1 and 100");
                total = total.add(money(price, "items[].price").multiply(BigDecimal.valueOf(qty)));
            }
        }
        if (total.signum() == 0 && body.total() != null) total = money(body.total(), "total");
        total = total.setScale(2, RoundingMode.HALF_UP); // before the check: 0.001 is above 0 and still nothing to pay
        if (total.signum() <= 0 || total.compareTo(MAX_AMOUNT) > 0) {
            throw invalid("Send items as [{\"name\",\"qty\",\"price\"}], or a total; the order total must be above 0 and at most 1000000");
        }
        return total;
    }

    /**
     * Checked before any arithmetic. Adding a number like 1e100000000 makes BigDecimal build
     * a hundred million digits, so one small request could hold a CPU core for minutes.
     */
    private static BigDecimal money(BigDecimal value, String field) {
        if (value.signum() < 0 || value.compareTo(MAX_AMOUNT) > 0 || value.scale() > 6 || value.scale() < -6) {
            throw invalid(field + " must be between 0 and 1000000 with at most 6 decimals");
        }
        return value;
    }

    private static ApiException invalid(String message) {
        return ApiException.badRequest("VALIDATION_FAILED", message);
    }

    private Point homeOf(UUID userId) {
        return db.sql("SELECT lat, lng FROM users WHERE id = ? AND lat IS NOT NULL").param(userId)
                .query((rs, n) -> new Point(rs.getDouble("lat"), rs.getDouble("lng"))).optional()
                .orElseThrow(() -> ApiException.badRequest("VALIDATION_FAILED", "drop {lat,lng} is required"));
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String hash(NewOrder body) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(write(body).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
