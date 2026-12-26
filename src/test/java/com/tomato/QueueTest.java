package com.tomato;

import static com.tomato.TestData.north;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.common.ApiException;
import com.tomato.common.Point;
import com.tomato.dispatch.DispatchService;
import com.tomato.dispatch.OfferService;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import com.tomato.rider.LocationStore;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

/** What the queue does when things do not go smoothly. */
@SpringBootTest(properties = {"app.dispatch.enabled=false", "app.refunds.enabled=false"})
class QueueTest {
    @Autowired TestData data;
    @Autowired StringRedisTemplate redis;
    @Autowired OfferService offers;
    @Autowired OrderService orders;
    @Autowired OrderRepository stored;
    @Autowired DispatchService dispatch;
    @Autowired JdbcClient db;
    @Autowired TransactionTemplate tx;
    @MockitoSpyBean LocationStore locations;

    private final Point kitchen = TestData.somewhere();

    @BeforeEach
    void emptyTheQueue() {
        data.emptyTheQueue();
    }

    @Test
    void aFreedRiderGoesToTheOrderThatWaitedLongest() {
        UUID restaurant = data.restaurant(kitchen);
        UUID rider = data.rider(kitchen, 1);
        UUID first = assignedOrder(restaurant, rider);
        UUID waiting = data.readyOrder(restaurant, kitchen);
        data.runQueue(); // finds nobody free
        UUID newer = data.readyOrder(restaurant, kitchen);

        deliver(first, rider);
        assertEquals(1, activeOrders(rider), "the request itself must not dispatch or free anything");
        assertEquals(List.of(), offers.pendingFor(rider));

        assertTrue(dispatch.runOne());
        assertEquals(List.of(waiting), offered(rider));
        while (dispatch.runOne()) { }
        assertEquals(List.of(waiting), offered(rider), "the newer order " + newer + " has to wait");
    }

    @Test
    void theOldestOrderIsNotSkippedWhileAnotherWorkerHoldsIt() throws Exception {
        UUID restaurant = data.restaurant(kitchen);
        UUID rider = data.rider(kitchen, 1);
        UUID first = assignedOrder(restaurant, rider);
        UUID oldest = data.readyOrder(restaurant, kitchen);
        data.readyOrder(restaurant, kitchen);
        data.runQueue(); // both have been tried and are waiting now
        deliver(first, rider);

        Thread otherWorker = whileAnotherWorkerHolds(oldest, () -> { });
        assertTrue(dispatch.runOne());
        otherWorker.join();
        assertEquals(List.of(oldest), offered(rider));
    }

    /** The other worker finds a rider for it while we wait. Then the freed rider is for the next order. */
    @Test
    void theNextOrderIsOfferedWhenTheOldestHasJustGoneToSomebodyElse() throws Exception {
        UUID restaurant = data.restaurant(kitchen);
        UUID rider = data.rider(kitchen, 1);
        UUID first = assignedOrder(restaurant, rider);
        UUID oldest = data.readyOrder(restaurant, kitchen);
        UUID next = data.readyOrder(restaurant, kitchen);
        data.runQueue();
        UUID somebodyElse = data.rider(north(kitchen, 200), 1);
        deliver(first, rider);

        Thread otherWorker = whileAnotherWorkerHolds(oldest, () ->
                db.sql("INSERT INTO offers(id, order_id, rider_id, status, expires_at) VALUES (?,?,?,'PENDING', now() + interval '30 seconds')")
                        .params(UUID.randomUUID(), oldest, somebodyElse).update());
        assertTrue(dispatch.runOne());
        otherWorker.join();
        assertEquals(List.of(oldest), offered(somebodyElse));
        assertEquals(List.of(next), offered(rider));
    }

    @Test
    void anOrderThatAlwaysFailsDoesNotBlockTheOnesBehindIt() {
        Point broken = north(kitchen, 50_000);
        doThrow(new IllegalStateException("simulated")).when(locations).nearest(eq(broken), anyDouble(), anyInt());
        data.readyOrder(data.restaurant(broken), broken);
        UUID rider = data.rider(kitchen, 1);
        UUID healthy = data.readyOrder(data.restaurant(kitchen), kitchen);

        assertThrows(IllegalStateException.class, dispatch::runOne);
        while (dispatch.runOne()) { }
        assertEquals(List.of(healthy), offered(rider));
    }

    /** Silent for 25 s: still online by the rule of 60 s, but an offer that nobody reads costs the food 30 s. */
    @Test
    void aRiderWhoWentQuietIsAskedLastAndNotLeftOut() {
        UUID restaurant = data.restaurant(kitchen);
        UUID quiet = data.rider(north(kitchen, 100), 1);
        UUID talking = data.rider(north(kitchen, 900), 1);
        redis.opsForZSet().add("riders:seen", quiet.toString(), System.currentTimeMillis() - 25_000);

        UUID first = data.readyOrder(restaurant, kitchen);
        data.runQueue();
        assertEquals(List.of(first), offered(talking));

        UUID second = data.readyOrder(restaurant, kitchen);
        data.runQueue();
        assertEquals(List.of(second), offered(quiet));
    }

    @Test
    void aWrongCounterDoesNotStopDispatchForEverybody() {
        UUID rider = data.rider(kitchen, 1);
        db.sql("INSERT INTO freed_slots(rider_id) VALUES (?)").param(rider).update(); // but this rider carries nothing
        UUID order = data.readyOrder(data.restaurant(kitchen), kitchen);
        data.runQueue();
        assertEquals(0, activeOrders(rider));
        assertEquals(List.of(order), offered(rider));
    }

    @Test
    void operationsCanGiveAnUncollectedOrderToAnotherRider() {
        UUID restaurant = data.restaurant(kitchen);
        UUID lost = data.rider(kitchen, 1);
        UUID order = assignedOrder(restaurant, lost);
        UUID oldOffer = db.sql("SELECT id FROM offers WHERE order_id = ?").param(order).query(UUID.class).single();
        UUID replacement = data.rider(north(kitchen, 200), 1);

        db.sql("UPDATE offers SET created_at = created_at - interval '1 hour' WHERE order_id = ?").param(order).update();
        offers.takeBack(order);
        data.runQueue();

        assertEquals(List.of(order), offered(replacement), "the rider who let it down is not asked again");
        assertEquals(0, activeOrders(lost));
        assertEquals("OFFER_EXPIRED", assertThrows(ApiException.class, () -> offers.accept(lost, oldOffer)).code);

        offers.accept(replacement, offers.pendingFor(replacement).get(0).offerId());
        orders.changeStatus(new AuthUser(replacement, Role.RIDER), order, OrderStatus.PICKED_UP);
        assertEquals("NOT_REASSIGNABLE", assertThrows(ApiException.class, () -> offers.takeBack(order)).code);
    }

    @Test
    void anOrderNobodyCanDeliverIsCancelledAfterTenMinutes() {
        UUID order = data.readyOrder(data.restaurant(kitchen), kitchen);
        db.sql("UPDATE dispatch_jobs SET enqueued_at = clock_timestamp() - interval '9 minutes' WHERE order_id = ?").param(order).update();
        data.runQueue();
        assertEquals(OrderStatus.READY, stored.get(order).status());
        db.sql("UPDATE dispatch_jobs SET enqueued_at = clock_timestamp() - interval '11 minutes' WHERE order_id = ?").param(order).update();
        data.runQueue();
        assertEquals(OrderStatus.CANCELLED, stored.get(order).status());
    }

    /** Returns once the other worker has the lock. It keeps it for 400 ms, and commits what it did. */
    private Thread whileAnotherWorkerHolds(UUID order, Runnable whatItDoes) throws InterruptedException {
        CountDownLatch held = new CountDownLatch(1);
        Thread otherWorker = Thread.ofVirtual().start(() -> tx.executeWithoutResult(status -> {
            db.sql("SELECT order_id FROM dispatch_jobs WHERE order_id = ? FOR UPDATE").param(order).query(UUID.class).single();
            whatItDoes.run();
            held.countDown();
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertTrue(held.await(10, TimeUnit.SECONDS), "the other worker never got the lock");
        return otherWorker;
    }

    private UUID assignedOrder(UUID restaurant, UUID rider) {
        UUID order = data.readyOrder(restaurant, kitchen);
        data.runQueue();
        offers.accept(rider, offers.pendingFor(rider).get(0).offerId());
        return order;
    }

    private void deliver(UUID order, UUID rider) {
        AuthUser user = new AuthUser(rider, Role.RIDER);
        orders.changeStatus(user, order, OrderStatus.PICKED_UP);
        orders.changeStatus(user, order, OrderStatus.DELIVERED);
    }

    private List<UUID> offered(UUID rider) {
        return offers.pendingFor(rider).stream().map(OfferService.Offer::orderId).toList();
    }

    private long activeOrders(UUID rider) {
        return data.count("SELECT active_orders FROM riders WHERE user_id = ?", rider);
    }
}
