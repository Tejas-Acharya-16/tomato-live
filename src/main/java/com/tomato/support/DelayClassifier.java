package com.tomato.support;

import com.tomato.order.Order;
import com.tomato.order.OrderRepository.Event;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** Rules, not an LLM: ops needs the same answer for the same data every time. */
public final class DelayClassifier {
    public enum Reason {
        ON_TIME, AWAITING_PAYMENT, RESTAURANT_NOT_ACCEPTING, SLOW_PREPARATION, NO_RIDER_AVAILABLE,
        SLOW_PICKUP, SLOW_DELIVERY, NOT_ACTIVE
    }

    public record Delay(Reason reason, long minutesInStage, String explanation) {}

    private DelayClassifier() {}

    public static Delay classify(Order order, List<Event> events, Instant now) {
        Instant since = order.createdAt();
        for (Event e : events) {
            boolean stageStart = e.note() == null ? e.status().equals(order.status().name())
                    : e.note().equals("rider assigned") && order.riderId() != null
                      && order.status().name().equals("READY");
            if (stageStart) since = e.at();
        }
        long minutes = Duration.between(since, now).toMinutes();

        return switch (order.status()) {
            case PLACED -> !order.paid()
                    ? late(minutes, 2, Reason.AWAITING_PAYMENT, "payment has not been confirmed")
                    : late(minutes, 3, Reason.RESTAURANT_NOT_ACCEPTING, "the restaurant has not accepted the order");
            case ACCEPTED -> late(minutes, 20, Reason.SLOW_PREPARATION, "the restaurant is still preparing the food");
            case READY -> order.riderId() == null
                    ? late(minutes, 2, Reason.NO_RIDER_AVAILABLE, "no rider has accepted the order yet")
                    : late(minutes, 10, Reason.SLOW_PICKUP, "the assigned rider has not picked up the food");
            case PICKED_UP -> late(minutes, 30, Reason.SLOW_DELIVERY, "the rider is taking longer than usual to arrive");
            case DELIVERED, CANCELLED -> new Delay(Reason.NOT_ACTIVE, minutes, "the order is " + order.status());
        };
    }

    private static Delay late(long minutes, long threshold, Reason reason, String explanation) {
        return minutes >= threshold
                ? new Delay(reason, minutes, explanation)
                : new Delay(Reason.ON_TIME, minutes, "the order is within the normal time for this stage");
    }
}
