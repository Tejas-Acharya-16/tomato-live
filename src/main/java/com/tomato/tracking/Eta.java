package com.tomato.tracking;

import com.tomato.common.Point;
import com.tomato.order.Order;
import com.tomato.order.OrderStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * A simple, explainable estimate. Roads: straight-line distance x 1.3, at 20 km/h. A rider with several
 * orders goes to the nearest next stop each time. A stage that is already late is not "nearly done".
 */
public final class Eta {
    /** What the estimate needs besides the order: everything its rider carries, and this kitchen's usual cooking time. */
    public record Basis(List<Order> carried, long cookingSeconds) {}

    static final long USUAL_COOKING = 600;
    private static final double ROAD_FACTOR = 1.3;
    private static final double METERS_PER_SECOND = 5.5;
    private static final long FIND_RIDER = 300; // until a rider has been found and has arrived
    private static final long COLLECT = 120;
    private static final long HAND_OVER = 60;

    private Eta() {}

    /** Null once the order is finished. {@code rider} is null while nobody is assigned, or when the rider is offline. */
    public static Long seconds(Order order, Point rider, Basis basis, Instant now) {
        long inStage = Math.max(0, Duration.between(order.changedAt(), now).toSeconds());
        long pickupToDrop = travel(order.pickup(), order.drop());
        return switch (order.status()) {
            case PLACED -> basis.cookingSeconds() + FIND_RIDER + pickupToDrop;
            case ACCEPTED -> stillToGo(basis.cookingSeconds(), inStage) + FIND_RIDER + pickupToDrop;
            case READY -> rider == null
                    ? FIND_RIDER + inStage / 4 + pickupToDrop
                    : Math.max(route(order, rider, basis.carried()), inStage / 4 + pickupToDrop);
            case PICKED_UP -> rider == null ? pickupToDrop : route(order, rider, basis.carried());
            case DELIVERED, CANCELLED -> null;
        };
    }

    /**
     * Counts down at first. But food that was promised in 10 minutes and has taken 40 will not be ready in
     * one: from then on expect another quarter of the time it has already taken.
     */
    private static long stillToGo(long usual, long elapsed) {
        return Math.max(usual - elapsed, Math.max(60, elapsed / 4));
    }

    /** Follows the rider from stop to stop until this order is delivered. */
    private static long route(Order order, Point rider, List<Order> carried) {
        List<Order> toCollect = new ArrayList<>();
        List<Order> toDeliver = new ArrayList<>();
        (order.status() == OrderStatus.READY ? toCollect : toDeliver).add(order);
        for (Order other : carried) {
            if (!other.id().equals(order.id())) (other.status() == OrderStatus.READY ? toCollect : toDeliver).add(other);
        }

        Point at = rider;
        long seconds = 0;
        while (true) {
            Order collect = nearest(at, toCollect, true);
            Order deliver = nearest(at, toDeliver, false);
            if (deliver == null || collect != null && at.metersTo(collect.pickup()) <= at.metersTo(deliver.drop())) {
                seconds += travel(at, collect.pickup()) + COLLECT;
                at = collect.pickup();
                List<Order> sameKitchen = toCollect.stream()
                        .filter(o -> o.restaurantId().equals(collect.restaurantId())).toList();
                toCollect.removeAll(sameKitchen);
                toDeliver.addAll(sameKitchen);
            } else {
                seconds += travel(at, deliver.drop());
                if (deliver.id().equals(order.id())) return seconds;
                seconds += HAND_OVER;
                at = deliver.drop();
                toDeliver.remove(deliver);
            }
        }
    }

    private static Order nearest(Point from, List<Order> orders, boolean pickup) {
        return orders.stream()
                .min(Comparator.comparingDouble(o -> from.metersTo(pickup ? o.pickup() : o.drop())))
                .orElse(null);
    }

    private static long travel(Point from, Point to) {
        return Math.round(from.metersTo(to) * ROAD_FACTOR / METERS_PER_SECOND);
    }
}
