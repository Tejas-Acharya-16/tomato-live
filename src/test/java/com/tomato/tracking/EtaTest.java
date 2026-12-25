package com.tomato.tracking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tomato.common.Point;
import com.tomato.order.Order;
import com.tomato.order.OrderStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EtaTest {
    private static final Instant NOW = Instant.parse("2026-12-25T14:00:00Z");
    private static final Point KITCHEN = new Point(12.97, 77.59);
    private static final UUID RESTAURANT = UUID.randomUUID();
    private static final UUID RIDER = UUID.randomUUID();

    @Test
    void theSecondOfTwoOppositeDropsWaitsForTheWholeRoundTrip() {
        Order north = order(OrderStatus.PICKED_UP, north(660), 0);
        Order south = order(OrderStatus.PICKED_UP, north(-670), 0);
        long first = eta(north, KITCHEN, north, south);
        long second = eta(south, KITCHEN, north, south);
        assertEquals(156, first, 3);                       // 660 m
        assertEquals(156 * 2 + 158 + 60, second, 5);       // there, hand over, back, and on to the other door
        // Once the first is delivered, only the way that is left counts.
        assertEquals(314, eta(south, north(660), south), 5);
    }

    @Test
    void ordersFromOneKitchenAreCollectedTogether() {
        Order near = order(OrderStatus.READY, north(500), 0);
        Order far = order(OrderStatus.READY, north(1000), 0);
        long alone = eta(far, KITCHEN, far);
        assertEquals(alone + 60, eta(far, KITCHEN, near, far), 2); // one collecting, plus the first hand-over on the way
    }

    @Test
    void lateFoodIsNotNearlyReady() {
        long early = eta(order(OrderStatus.ACCEPTED, KITCHEN, 60), null);
        long due = eta(order(OrderStatus.ACCEPTED, KITCHEN, 8 * 60), null);
        long veryLate = eta(order(OrderStatus.ACCEPTED, KITCHEN, 85 * 60), null);
        assertEquals(9 * 60 + 300, early);
        assertTrue(due < early);
        assertEquals(85 * 60 / 4 + 300, veryLate);
    }

    @Test
    void waitingForARiderNeverPromisesLess() {
        assertTrue(eta(order(OrderStatus.READY, KITCHEN, 240), null) > eta(order(OrderStatus.READY, KITCHEN, 0), null));
    }

    @Test
    void theEtaFallsWithEveryStep() {
        Point drop = north(2000);
        long placed = eta(order(OrderStatus.PLACED, drop, 0), null);
        long ready = eta(order(OrderStatus.READY, drop, 0), null);
        Order assigned = order(OrderStatus.READY, drop, 0);
        Order onTheWay = order(OrderStatus.PICKED_UP, drop, 0);
        long coming = eta(assigned, north(-300), assigned);
        long picked = eta(onTheWay, KITCHEN, onTheWay);
        long close = eta(onTheWay, north(1900), onTheWay);
        assertTrue(placed > ready && ready > coming && coming > picked && picked > close, 
                placed + " " + ready + " " + coming + " " + picked + " " + close);
    }

    private static long eta(Order order, Point rider, Order... carried) {
        return Eta.seconds(order, rider, new Eta.Basis(List.of(carried), Eta.USUAL_COOKING), NOW);
    }

    private static Order order(OrderStatus status, Point drop, long secondsInStage) {
        return new Order(UUID.randomUUID(), UUID.randomUUID(), RESTAURANT, RIDER, status, true, BigDecimal.TEN, "[]",
                drop, KITCHEN, "h", NOW.minusSeconds(3600), NOW.minusSeconds(secondsInStage));
    }

    private static Point north(double meters) {
        return new Point(KITCHEN.lat() + meters / 111_195, KITCHEN.lng());
    }
}
