package com.tomato;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.auth.UserService;
import com.tomato.common.ApiException;
import com.tomato.common.Point;
import com.tomato.dispatch.DispatchService;
import com.tomato.dispatch.OfferService;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import com.tomato.rider.LocationStore;
import java.math.BigDecimal;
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
@SpringBootTest(properties = {"app.dispatch.enabled=false"})
class DispatchRaceTest {
    @Autowired UserService users;
    @Autowired OrderService orders;
    @Autowired OfferService offers;
    @Autowired DispatchService dispatch;
    @Autowired LocationStore locations;
    @Autowired JdbcClient db;

    // Far from any other data in a shared dev database.
    private final Point here = new Point(-40.0 + Math.random(), 100.0 + Math.random());

    /** Orders left waiting by an earlier run could be near enough to take one of our riders. */
    @BeforeEach
    void emptyTheQueue() {
        db.sql("DELETE FROM dispatch_jobs").update();
    }

    @Test
    void parallelDispatchNeverDoubleAssignsOrOverfills() throws Exception {
        List<UUID> riders = riders(20);
        readyOrders(60);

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

        assertEquals(0, count("SELECT count(*) FROM riders WHERE active_orders > capacity"));
        assertEquals(0, count("""
                SELECT count(*) FROM riders r WHERE active_orders <>
                  (SELECT count(*) FROM orders o WHERE o.rider_id = r.user_id AND o.status NOT IN ('DELIVERED','CANCELLED'))"""));
        assertEquals(0, count("SELECT count(*) FROM (SELECT order_id FROM offers WHERE status='ACCEPTED' GROUP BY 1 HAVING count(*) > 1) x"));
        // 20 riders x capacity 2 = at most 40 of the 60 orders
        assertEquals(40, count("SELECT count(*) FROM orders WHERE rider_id IN (SELECT user_id FROM riders) AND drop_lat = " + here.lat()));
    }

    @Test
    void acceptingAfterTheTimeoutIsRejected() {
        UUID rider = riders(1).get(0);
        readyOrders(1);
        while (dispatch.runOne()) { }
        var offer = offers.pendingFor(rider).get(0);
        db.sql("UPDATE offers SET expires_at = clock_timestamp() - interval '1 second' WHERE id = ?")
                .param(offer.offerId()).update();

        var error = assertThrows(ApiException.class, () -> offers.accept(rider, offer.offerId()));
        assertEquals("OFFER_EXPIRED", error.code);
    }

    private List<UUID> riders(int n) {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            UUID id = users.create(Role.RIDER, "r", null, null, null, 2);
            locations.ping(id, here);
            ids.add(id);
        }
        return ids;
    }

    private void readyOrders(int n) {
        UUID restaurant = users.create(Role.RESTAURANT, "rest", null, null, here, 0);
        AuthUser customer = new AuthUser(users.create(Role.CUSTOMER, "c", null, null, here, 0), Role.CUSTOMER);
        AuthUser kitchen = new AuthUser(restaurant, Role.RESTAURANT);
        var body = new OrderService.NewOrder(restaurant, null, BigDecimal.TEN, here);
        for (int i = 0; i < n; i++) {
            UUID id = orders.create(customer, UUID.randomUUID().toString(), body).order().id();
            db.sql("UPDATE orders SET paid = TRUE WHERE id = ?").param(id).update();
            orders.changeStatus(kitchen, id, OrderStatus.ACCEPTED);
            orders.changeStatus(kitchen, id, OrderStatus.READY);
        }
    }

    private long count(String sql) {
        return db.sql(sql).query(Long.class).single();
    }
}
