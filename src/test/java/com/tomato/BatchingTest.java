package com.tomato;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.auth.UserService;
import com.tomato.common.Point;
import com.tomato.dispatch.DispatchService;
import com.tomato.dispatch.OfferService;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import com.tomato.rider.LocationStore;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Two orders from one restaurant, and a second rider who is always closer than the first. */
@SpringBootTest(properties = {"app.dispatch.enabled=false"})
class BatchingTest {
    @Autowired UserService users;
    @Autowired OrderService orders;
    @Autowired OfferService offers;
    @Autowired DispatchService dispatch;
    @Autowired LocationStore locations;
    @Autowired JdbcClient db;

    private final Point kitchen = new Point(-50.0 + Math.random(), 60.0 + Math.random());
    private final Point firstDrop = north(kitchen, 2000);

    /** Orders left waiting by an earlier run could be near enough to take one of our riders. */
    @BeforeEach
    void emptyTheQueue() {
        db.sql("DELETE FROM dispatch_jobs").update();
    }

    @Test
    void aNearbyDropGoesToTheRiderAlreadyCollectingThere() {
        assertEquals("busy rider", whoGetsTheSecondOrder(north(firstDrop, 500)));
    }

    @Test
    void aFarDropGoesToTheNearestRider() {
        assertEquals("closer rider", whoGetsTheSecondOrder(north(kitchen, -4000)));
    }

    private String whoGetsTheSecondOrder(Point secondDrop) {
        UUID restaurant = users.create(Role.RESTAURANT, "rest", null, null, kitchen, 0);
        UUID busy = rider(north(kitchen, 800));
        UUID first = readyOrder(restaurant, firstDrop);
        offers.accept(busy, offerFor(first, busy).offerId());

        UUID closer = rider(north(kitchen, 100));
        UUID second = readyOrder(restaurant, secondDrop);
        run(second);
        UUID asked = db.sql("SELECT rider_id FROM offers WHERE order_id = ?").param(second).query(UUID.class).single();
        return asked.equals(busy) ? "busy rider" : asked.equals(closer) ? "closer rider" : "somebody else";
    }

    private OfferService.Offer offerFor(UUID order, UUID rider) {
        run(order);
        List<OfferService.Offer> open = offers.pendingFor(rider);
        assertEquals(List.of(order), open.stream().map(OfferService.Offer::orderId).toList());
        return open.get(0);
    }

    private void run(UUID order) {
        db.sql("UPDATE dispatch_jobs SET run_at = clock_timestamp() WHERE order_id = ?").param(order).update();
        while (dispatch.runOne()) { }
    }

    private UUID rider(Point at) {
        UUID id = users.create(Role.RIDER, "r", null, null, null, 2);
        locations.ping(id, at);
        return id;
    }

    private UUID readyOrder(UUID restaurant, Point drop) {
        AuthUser customer = new AuthUser(users.create(Role.CUSTOMER, "c", null, null, drop, 0), Role.CUSTOMER);
        AuthUser owner = new AuthUser(restaurant, Role.RESTAURANT);
        var body = new OrderService.NewOrder(restaurant, null, BigDecimal.TEN, drop);
        UUID id = orders.create(customer, UUID.randomUUID().toString(), body).order().id();
        db.sql("UPDATE orders SET paid = TRUE WHERE id = ?").param(id).update();
        orders.changeStatus(owner, id, OrderStatus.ACCEPTED);
        orders.changeStatus(owner, id, OrderStatus.READY);
        return id;
    }

    private static Point north(Point from, double meters) {
        return new Point(from.lat() + meters / 111_000, from.lng());
    }
}
