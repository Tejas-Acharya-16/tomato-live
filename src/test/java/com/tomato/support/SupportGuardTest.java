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
        assertEquals(true, SupportService.contradicts("Your order has been delivered.", preparing));
        assertEquals(true, SupportService.contradicts("Your food is on its way!", preparing));
        assertEquals(true, SupportService.contradicts("It was picked up.", preparing));
        assertEquals(false, SupportService.contradicts("It has not been delivered; it will be picked up soon.", preparing));
        assertEquals(false, SupportService.contradicts("I can share more once it has been picked up.", preparing));
        assertEquals(true, SupportService.contradicts("When I checked, it was delivered.", preparing));
        assertEquals(false, SupportService.contradicts("Your food is on its way.", order(OrderStatus.PICKED_UP)));
        // Two honest answers from the live log that used to be thrown away, and a lie dressed like them.
        assertEquals(false, SupportService.contradicts("I cannot confirm your order was delivered, as it is PLACED.", preparing));
        assertEquals(false, SupportService.contradicts(
                "I cannot confirm your order has been delivered as it is still on the way.", order(OrderStatus.PICKED_UP)));
        assertEquals(true, SupportService.contradicts("I cannot say why but it was delivered.", preparing));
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
