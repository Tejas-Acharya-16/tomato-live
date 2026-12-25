package com.tomato;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.common.ApiException;
import com.tomato.common.Point;
import com.tomato.dispatch.DispatchService;
import com.tomato.dispatch.OfferService;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Needs a real Postgres and Redis (docker compose up postgres redis). */
@SpringBootTest(properties = {"app.dispatch.enabled=false", "app.refunds.enabled=false"})
class DispatchRaceTest {
    @Autowired TestData data;
    @Autowired OfferService offers;
    @Autowired DispatchService dispatch;
    @Autowired OrderService orders;
    @Autowired OrderRepository stored;
    @Autowired JdbcClient db;

    // Far from any other data in a shared dev database.
    private final Point here = new Point(-40.0 + Math.random(), 100.0 + Math.random());

    @BeforeEach
    void emptyTheQueue() {
        data.emptyTheQueue();
    }

    @Test
    void parallelDispatchNeverDoubleAssignsOrOverfills() throws Exception {
        List<UUID> riders = new ArrayList<>();
        for (int i = 0; i < 20; i++) riders.add(data.rider(here, 2));
        UUID restaurant = data.restaurant(here);
        for (int i = 0; i < 60; i++) data.readyOrder(restaurant, here);

        try (var pool = Executors.newFixedThreadPool(16)) {
            for (int round = 0; round < 5; round++) {
                db.sql("UPDATE dispatch_jobs SET run_at = clock_timestamp()").update();
                List<Callable<Void>> work = new ArrayList<>();
                for (int i = 0; i < 16; i++) {
                    work.add(() -> {
                        while (dispatch.runOne()) { }
                        return null;
                    });
                }
                for (var f : pool.invokeAll(work)) f.get(); // surface deadlocks
                assertEquals(0, db.sql("""
                        SELECT count(*) FROM riders r WHERE r.user_id IN (:riders) AND r.capacity < r.active_orders
                          + (SELECT count(*) FROM offers f WHERE f.rider_id = r.user_id AND f.status = 'PENDING' AND f.expires_at > clock_timestamp())
                        """).param("riders", riders).query(Long.class).single(), "nobody is asked for more than they can carry");
                // Every open offer is accepted twice at the same moment.
                List<Callable<Void>> accepts = new ArrayList<>();
                for (UUID rider : riders) {
                    for (var offer : offers.pendingFor(rider)) {
                        Callable<Void> accept = () -> {
                            try {
                                offers.accept(rider, offer.offerId());
                            } catch (ApiException expected) {
                                // losing the race is allowed; breaking an invariant is not
                            }
                            return null;
                        };
                        accepts.add(accept);
                        accepts.add(accept);
                    }
                }
                for (var f : pool.invokeAll(accepts)) f.get();
            }
        }

        assertEquals(0, data.count("SELECT count(*) FROM riders WHERE active_orders > capacity"));
        assertEquals(0, data.count("SELECT count(*) FROM (SELECT order_id FROM offers WHERE status='ACCEPTED' GROUP BY 1 HAVING count(*) > 1) x"));
        // 20 riders x capacity 2 = exactly 40 of the 60 orders, and each rider's counter agrees with the orders.
        assertEquals(40, data.count("SELECT count(*) FROM orders WHERE restaurant_id = ? AND rider_id IS NOT NULL", restaurant));
        assertEquals(40, data.count("""
                SELECT sum(active_orders) FROM riders
                 WHERE user_id IN (SELECT rider_id FROM orders WHERE restaurant_id = ?)""", restaurant));
    }

    /** The two can come in either order. What must not remain is a rider who is on the way to a cancelled order. */
    @Test
    void acceptingAndCancellingAtTheSameMomentLeavesNoRiderBehind() {
        UUID restaurant = data.restaurant(here);
        UUID rider = data.rider(here, 1);
        for (int i = 0; i < 40; i++) {
            UUID order = data.readyOrder(restaurant, here);
            data.runQueue();
            var offer = offers.pendingFor(rider).get(0);
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                pool.submit(() -> offers.accept(rider, offer.offerId()));
                pool.submit(() -> orders.changeStatus(new AuthUser(restaurant, Role.RESTAURANT), order, OrderStatus.CANCELLED));
            }
            data.runQueue();
            assertEquals(OrderStatus.CANCELLED, stored.get(order).status());
            assertEquals(0, data.count("SELECT active_orders FROM riders WHERE user_id = ?", rider), "round " + i);
        }
    }

    @Test
    void acceptIsRefusedForAStrangerAndForAFullRider() {
        UUID rider = data.rider(here, 1);
        UUID restaurant = data.restaurant(here);
        data.readyOrder(restaurant, here);
        data.runQueue();
        var offer = offers.pendingFor(rider).get(0);
        UUID stranger = data.rider(here, 1);
        assertEquals("NOT_FOUND", assertThrows(ApiException.class, () -> offers.accept(stranger, offer.offerId())).code);
        offers.accept(rider, offer.offerId());

        // Dispatch never makes a second offer to a full rider. If it did, accepting must still refuse.
        UUID second = data.readyOrder(restaurant, here);
        UUID wrongOffer = UUID.randomUUID();
        db.sql("INSERT INTO offers(id, order_id, rider_id, status, expires_at) VALUES (?,?,?,'PENDING', now() + interval '30 seconds')")
                .params(wrongOffer, second, rider).update();
        assertEquals("AT_CAPACITY", assertThrows(ApiException.class, () -> offers.accept(rider, wrongOffer)).code);
    }

    @Test
    void acceptingAfterTheTimeoutIsRejected() {
        UUID rider = data.rider(here, 2);
        data.readyOrder(data.restaurant(here), here);
        data.runQueue();
        var offer = offers.pendingFor(rider).get(0);
        db.sql("UPDATE offers SET expires_at = clock_timestamp() - interval '1 second' WHERE id = ?")
                .param(offer.offerId()).update();

        var error = assertThrows(ApiException.class, () -> offers.accept(rider, offer.offerId()));
        assertEquals("OFFER_EXPIRED", error.code);
    }
}
