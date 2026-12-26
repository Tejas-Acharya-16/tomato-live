package com.tomato;

import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.auth.UserService;
import com.tomato.common.Point;
import com.tomato.dispatch.DispatchService;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import com.tomato.rider.LocationStore;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Riders and ready orders for the dispatch tests, which run the worker by hand. */
@Component
class TestData {
    private static final AtomicInteger places = new AtomicInteger();
    private static final double LNG = Math.random() * 180;
    private final UserService users;
    private final OrderService orders;
    private final LocationStore locations;
    private final DispatchService dispatch;
    private final JdbcClient db;

    TestData(UserService users, OrderService orders, LocationStore locations, DispatchService dispatch, JdbcClient db) {
        this.users = users;
        this.orders = orders;
        this.locations = locations;
        this.dispatch = dispatch;
        this.db = db;
    }

    /**
     * A place more than 100 km from every other place of this run. Random places were now and then so close that
     * a rider of one test was offered an order of another.
     */
    static Point somewhere() {
        return new Point(-60.0 + places.getAndIncrement(), LNG);
    }

    /** Work left behind by an earlier run could be near enough to take one of our riders. */
    void emptyTheQueue() {
        db.sql("DELETE FROM dispatch_jobs").update();
        while (dispatch.runOne()) { }
    }

    UUID restaurant(Point at) {
        return users.create(Role.RESTAURANT, "rest", null, null, at, 0);
    }

    UUID rider(Point at, int capacity) {
        UUID id = users.create(Role.RIDER, "r", null, null, null, capacity);
        locations.ping(id, at);
        return id;
    }

    UUID readyOrder(UUID restaurant, Point drop) {
        AuthUser customer = new AuthUser(users.create(Role.CUSTOMER, "c", null, null, drop, 0), Role.CUSTOMER);
        AuthUser kitchen = new AuthUser(restaurant, Role.RESTAURANT);
        var body = new OrderService.NewOrder(restaurant, null, BigDecimal.TEN, drop);
        UUID id = orders.create(customer, UUID.randomUUID().toString(), body).order().id();
        db.sql("UPDATE orders SET paid = TRUE WHERE id = ?").param(id).update();
        orders.changeStatus(kitchen, id, OrderStatus.ACCEPTED);
        orders.changeStatus(kitchen, id, OrderStatus.READY);
        return id;
    }

    /** Makes every waiting order due, then works until nothing is left to do. */
    void runQueue() {
        db.sql("UPDATE dispatch_jobs SET run_at = clock_timestamp()").update();
        while (dispatch.runOne()) { }
    }

    long count(String sql, Object... params) {
        return db.sql(sql).params(params).query(Long.class).single();
    }

    static Point north(Point from, double meters) {
        return new Point(from.lat() + meters / 111_000, from.lng());
    }
}
