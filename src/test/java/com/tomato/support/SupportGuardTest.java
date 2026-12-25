package com.tomato.support;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tomato.common.Point;
import com.tomato.order.Order;
import com.tomato.order.OrderStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** What the model writes is checked against the data before a customer sees it. */
class SupportGuardTest {
    private static Order order(OrderStatus status) {
        Point here = new Point(12.97, 77.59);
        return new Order(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null, status, true,
                BigDecimal.TEN, "[]", here, here, "h", Instant.now());
    }

    @Test
    void rejectsAStageTheOrderHasNotReached() {
        Order preparing = order(OrderStatus.ACCEPTED);
        assertEquals(true, SupportService.namesAStageNotReached("Your order has been delivered.", preparing));
        assertEquals(true, SupportService.namesAStageNotReached("Your food is on its way!", preparing));
        assertEquals(true, SupportService.namesAStageNotReached("The status is PICKED_UP.", preparing));
        assertEquals(true, SupportService.namesAStageNotReached("It was cancelled.", preparing));
        // Honest, but easy to misread, so the customer gets the plain facts instead.
        assertEquals(true, SupportService.namesAStageNotReached("I cannot confirm it was delivered.", preparing));
        assertEquals(false, SupportService.namesAStageNotReached("The restaurant accepted it just now.", preparing));
    }

    @Test
    void acceptsTheStageTheOrderIsInAndTheOnesBefore() {
        assertEquals(false, SupportService.namesAStageNotReached("Your food is on its way.", order(OrderStatus.PICKED_UP)));
        assertEquals(false, SupportService.namesAStageNotReached("Picked up, then delivered.", order(OrderStatus.DELIVERED)));
        assertEquals(false, SupportService.namesAStageNotReached("The order was cancelled.", order(OrderStatus.CANCELLED)));
    }

    @Test
    void rejectsMinutesNoToolReturned() {
        Set<Long> fromTools = Set.of(12L, 3L);
        assertEquals(true, SupportService.minutesComeFromTools("About 12 minutes away.", fromTools));
        assertEquals(true, SupportService.minutesComeFromTools("A 3-minute wait so far.", fromTools));
        assertEquals(false, SupportService.minutesComeFromTools("It will reach you in 5 mins.", fromTools));
        assertEquals(true, SupportService.minutesComeFromTools("It is being prepared.", fromTools));
    }
}
