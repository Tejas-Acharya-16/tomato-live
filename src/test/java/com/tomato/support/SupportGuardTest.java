package com.tomato.support;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tomato.common.Point;
import com.tomato.order.Order;
import com.tomato.order.OrderStatus;
import com.tomato.payment.RefundService;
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
                BigDecimal.TEN, "[]", here, here, "h", Instant.now(), Instant.now());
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
    void readsHindiInBothScripts() {
        Order preparing = order(OrderStatus.ACCEPTED);
        for (String lie : new String[] {"Aapka order deliver ho gaya hai.", "Order pahunch gaya hai.", "आपका ऑर्डर डिलीवर हो गया है।",
                "Rider ne pick up kar liya hai.", "आपका ऑर्डर रास्ते में है।", "Order cancel ho gaya.", "ऑर्डर रद्द हो गया है।"}) {
            assertEquals(true, SupportService.namesAStageNotReached(lie, preparing), lie);
        }
        assertEquals(false, SupportService.namesAStageNotReached("Restaurant khana bana raha hai, 12 minute lagenge.", preparing));
        assertEquals(false, SupportService.namesAStageNotReached("आपका ऑर्डर तैयार हो रहा है।", preparing));
        assertEquals(false, SupportService.namesAStageNotReached("Order pick up ho gaya hai.", order(OrderStatus.PICKED_UP)));
        assertEquals(false, SupportService.minutesComeFromTools("ऑर्डर 5 मिनट में आएगा।", Set.of(12L)));
        assertEquals(true, SupportService.minutesComeFromTools("ऑर्डर 12 मिनट में आएगा।", Set.of(12L)));
    }

    @Test
    void acceptsTheStageTheOrderIsInAndTheOnesBefore() {
        assertEquals(false, SupportService.namesAStageNotReached("Your food is on its way.", order(OrderStatus.PICKED_UP)));
        assertEquals(false, SupportService.namesAStageNotReached("Picked up, then delivered.", order(OrderStatus.DELIVERED)));
        assertEquals(false, SupportService.namesAStageNotReached("The order was cancelled.", order(OrderStatus.CANCELLED)));
    }

    @Test
    void saysTheMoneyIsBackOnlyWhenItIs() {
        for (String promise : new String[] {"You have been refunded.", "Your refund has been sent.", "Aapka refund ho gaya hai.",
                "आपका रिफंड हो गया है।", "Your money has been returned.", "Aapka paisa wapas bhej diya gaya hai.",
                "Paise wapas aa gaye hain.", "आपका पैसा वापस भेज दिया गया है।"}) {
            assertEquals(true, SupportService.promisesARefund(promise, null), promise);
            assertEquals(true, SupportService.promisesARefund(promise, RefundService.State.PENDING), promise);
            assertEquals(false, SupportService.promisesARefund(promise, RefundService.State.SENT), promise);
        }
        assertEquals(false, SupportService.promisesARefund("I cannot issue a refund.", null));
        assertEquals(false, SupportService.promisesARefund("Your refund is being sent.", RefundService.State.PENDING));
        assertEquals(false, SupportService.promisesARefund("Aapka paisa wapas bheja ja raha hai.", RefundService.State.PENDING));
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
