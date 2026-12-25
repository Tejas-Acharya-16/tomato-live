package com.tomato;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tomato.common.ApiException;
import com.tomato.common.Point;
import com.tomato.dispatch.DispatchService;
import com.tomato.dispatch.OfferService;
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
