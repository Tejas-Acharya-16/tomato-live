package com.tomato;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.auth.UserService;
import com.tomato.common.Point;
import com.tomato.order.Order;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import com.tomato.payment.PaymentController;
import com.tomato.payment.PaymentProvider;
import com.tomato.payment.RefundService;
import com.tomato.payment.SignatureVerifier;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** Nobody loses money, and nobody gets it back twice. */
@SpringBootTest(properties = {"app.dispatch.enabled=false", "app.refunds.enabled=false", "app.webhook-secret=test-secret"})
class RefundTest {
    @Autowired RefundService refunds;
    @Autowired OrderService orders;
    @Autowired OrderRepository stored;
    @Autowired UserService users;
    @Autowired PaymentController payments;
    @Autowired JdbcClient db;
    @MockitoSpyBean PaymentProvider provider;

    private AuthUser customer;
    private UUID order;

    @BeforeEach
    void oneOrder() {
        Point here = new Point(-40.0, 60.0);
        customer = new AuthUser(users.create(Role.CUSTOMER, "c", null, null, here, 0), Role.CUSTOMER);
        UUID restaurant = users.create(Role.RESTAURANT, "r", null, null, here, 0);
        order = orders.create(customer, UUID.randomUUID().toString(),
                new OrderService.NewOrder(restaurant, null, new BigDecimal("180"), here)).order().id();
    }

    @Test
    void cancellingManyTimesAtOncePaysBackOnce() throws Exception {
        pay();
        AtomicInteger cancelled = new AtomicInteger();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) {
                pool.submit(() -> {
                    orders.changeStatus(customer, order, OrderStatus.CANCELLED);
                    return cancelled.incrementAndGet();
                });
            }
        }
        assertEquals(1, cancelled.get());
        assertEquals(RefundService.State.PENDING, state());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) pool.submit(this::sendAll);
        }
        assertEquals(RefundService.State.SENT, state());
        verify(provider, times(1)).refund(eq(order), any());
        assertEquals(1, stored.events(order).stream().filter(e -> "refund sent".equals(e.note())).count());
    }

    /** The provider paid, but its answer got lost. We must ask again, and the same key tells it that it is the same refund. */
    @Test
    void aFailedRefundIsTriedAgainLaterWithTheSameKey() {
        pay();
        orders.changeStatus(customer, order, OrderStatus.CANCELLED);
        doThrow(new IllegalStateException("timeout")).doReturn("ref_1").when(provider).refund(eq(order), any());
        sendAll();
        assertEquals(RefundService.State.PENDING, state());
        verify(provider, times(1)).refund(eq(order), any()); // not hammered: the next try is a minute away
        db.sql("UPDATE refunds SET run_at = clock_timestamp() WHERE order_id = ?").param(order).update();
        sendAll();
        assertEquals(RefundService.State.SENT, state());
        verify(provider, times(2)).refund(order, new BigDecimal("180.00"));
    }

    @Test
    void moneyForAnOrderThatIsAlreadyCancelledGoesBack() {
        orders.changeStatus(customer, order, OrderStatus.CANCELLED);
        sendAll();
        assertNull(state()); // never paid, nothing owed
        verify(provider, never()).refund(eq(order), any());
        pay();
        sendAll();
        assertEquals(RefundService.State.SENT, state());
    }

    @Test
    void cancellingAndPayingAtTheSameMomentNeverKeepsTheMoney() throws Exception {
        for (int i = 0; i < 15; i++) {
            oneOrder();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                pool.submit(this::pay);
                pool.submit(() -> orders.changeStatus(customer, order, OrderStatus.CANCELLED));
            }
            sendAll();
            Order now = stored.get(order);
            assertTrue(now.paid() && now.status() == OrderStatus.CANCELLED);
            assertEquals(RefundService.State.SENT, state());
        }
    }

    private void sendAll() {
        while (refunds.sendOne()) { }
    }

    private RefundService.State state() {
        return refunds.stateOf(stored.get(order));
    }

    private void pay() {
        byte[] body = ("{\"id\":\"evt_" + UUID.randomUUID() + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + order + "\",\"amount\":180}}").getBytes(StandardCharsets.UTF_8);
        payments.webhook(SignatureVerifier.header("test-secret", Instant.now().getEpochSecond(), body), body);
    }
}
