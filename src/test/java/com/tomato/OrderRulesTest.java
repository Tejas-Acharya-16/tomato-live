package com.tomato;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.auth.UserService;
import com.tomato.common.ApiException;
import com.tomato.common.Point;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import com.tomato.payment.PaymentService;
import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The rules of the brief for orders and payments, checked against the real database. */
@SpringBootTest(properties = {"app.dispatch.enabled=false", "app.refunds.enabled=false"})
class OrderRulesTest {
    private static final Map<OrderStatus, Set<OrderStatus>> LEGAL = Map.of(
            OrderStatus.PLACED, EnumSet.of(OrderStatus.ACCEPTED, OrderStatus.CANCELLED),
            OrderStatus.ACCEPTED, EnumSet.of(OrderStatus.READY, OrderStatus.CANCELLED),
            OrderStatus.READY, EnumSet.of(OrderStatus.PICKED_UP, OrderStatus.CANCELLED),
            OrderStatus.PICKED_UP, EnumSet.of(OrderStatus.DELIVERED),
            OrderStatus.DELIVERED, EnumSet.noneOf(OrderStatus.class),
            OrderStatus.CANCELLED, EnumSet.noneOf(OrderStatus.class));
    private static final BigDecimal PRICE = new BigDecimal("180");

    @Autowired OrderService orders;
    @Autowired OrderRepository stored;
    @Autowired PaymentService payments;
    @Autowired UserService users;
    @Autowired TestData data;
    @Autowired JdbcClient db;

    private final Point here = new Point(-50.0, 70.0);
    private AuthUser customer;
    private AuthUser kitchen;
    private UUID order;

    @BeforeEach
    void oneOrder() {
        customer = new AuthUser(users.create(Role.CUSTOMER, "c", null, null, here, 0), Role.CUSTOMER);
        kitchen = new AuthUser(data.restaurant(here), Role.RESTAURANT);
        order = place("first", PRICE);
    }

    /** All 36 pairs, asked by an admin, who is allowed every step that is legal. */
    @Test
    void onlyTheStepsOfTheBriefArePossible() {
        AuthUser admin = new AuthUser(UUID.randomUUID(), Role.ADMIN);
        UUID rider = data.rider(here, 2);
        for (OrderStatus from : OrderStatus.values()) {
            for (OrderStatus to : OrderStatus.values()) {
                db.sql("UPDATE orders SET status = ?, paid = TRUE, rider_id = ? WHERE id = ?").params(from.name(), rider, order).update();
                if (LEGAL.get(from).contains(to)) {
                    assertEquals(to, orders.changeStatus(admin, order, to).status());
                } else {
                    assertRefused("INVALID_TRANSITION", () -> orders.changeStatus(admin, order, to));
                    assertEquals(from, stored.get(order).status());
                }
            }
        }
        data.emptyTheQueue();
    }

    @Test
    void nothingIsCookedBeforeItIsPaid() {
        assertRefused("PAYMENT_REQUIRED", () -> orders.changeStatus(kitchen, order, OrderStatus.ACCEPTED));
        payments.confirm(newEvent(), order, PRICE);
        assertEquals(OrderStatus.ACCEPTED, orders.changeStatus(kitchen, order, OrderStatus.ACCEPTED).status());
    }

    @Test
    void oneKeyMakesOneOrder() {
        Set<UUID> ids = ConcurrentHashMap.newKeySet();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) pool.submit(() -> ids.add(place("pressed twenty times", PRICE)));
        }
        assertEquals(1, ids.size());
        assertEquals(2, data.count("SELECT count(*) FROM orders WHERE customer_id = ?", customer.id()));
        assertRefused("IDEMPOTENCY_KEY_REUSED", () -> place("pressed twenty times", new BigDecimal("999")));
    }

    @Test
    void aRepeatedPaymentCountsOnce() {
        String event = newEvent();
        assertTrue(payments.confirm(event, order, PRICE));
        assertFalse(payments.confirm(event, order, PRICE));
        assertEquals(1, stored.events(order).stream().filter(e -> "payment received".equals(e.note())).count());
    }

    @Test
    void aWrongAmountDoesNotPayAndLeavesNoTrace() {
        String event = newEvent();
        assertRefused("AMOUNT_MISMATCH", () -> payments.confirm(event, order, new BigDecimal("1")));
        assertFalse(stored.get(order).paid());
        assertTrue(payments.confirm(event, order, PRICE), "the event was rolled back too, so the corrected one is new");
    }

    private UUID place(String key, BigDecimal price) {
        return orders.create(customer, key, new OrderService.NewOrder(kitchen.id(), null, price, here)).order().id();
    }

    private static String newEvent() {
        return "evt_" + UUID.randomUUID();
    }

    private static void assertRefused(String code, Runnable action) {
        assertEquals(code, assertThrows(ApiException.class, action::run).code);
    }
}
