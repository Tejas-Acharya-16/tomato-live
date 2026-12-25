package com.tomato.tracking;

import com.tomato.common.Point;
import com.tomato.order.Order;
import java.time.Duration;
import java.time.Instant;

/** A simple, explainable estimate: straight-line distance x 1.3 for roads, at 20 km/h. */
public final class Eta {
    private static final double ROAD_FACTOR = 1.3;
    private static final double METERS_PER_SECOND = 5.5;
    private static final long PREP_SECONDS = 900;
    private static final long HANDOVER_SECONDS = 120;
    private static final long FIND_RIDER_SECONDS = 300;

    private Eta() {}

    public static Long seconds(Order order, Point rider) {
        long pickupToDrop = travel(order.pickup(), order.drop());
        return switch (order.status()) {
            case PLACED, ACCEPTED -> {
                long elapsed = Duration.between(order.createdAt(), Instant.now()).toSeconds();
                yield Math.max(60, PREP_SECONDS - elapsed) + pickupToDrop;
            }
            case READY -> rider == null
                    ? FIND_RIDER_SECONDS + pickupToDrop
                    : travel(rider, order.pickup()) + HANDOVER_SECONDS + pickupToDrop;
            case PICKED_UP -> rider == null ? pickupToDrop : travel(rider, order.drop());
            case DELIVERED, CANCELLED -> null;
        };
    }

    private static long travel(Point from, Point to) {
        return Math.round(from.metersTo(to) * ROAD_FACTOR / METERS_PER_SECOND);
    }
}
