package com.tomato.support;

import com.tomato.order.Order;
import com.tomato.order.OrderStatus;
import com.tomato.payment.RefundService;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Holds what the model wrote against the data, before a customer sees it. The prompt asks for the same things,
 * but a prompt is a request and this is a rule.
 */
final class AnswerCheck {
    private AnswerCheck() {}

    static boolean passes(String text, Order order, RefundService.State refund, Set<Long> minutesFromTools) {
        return !text.isBlank() && !namesAStageNotReached(text, order) && !promisesARefund(text, refund)
                && minutesComeFromTools(text, minutesFromTools);
    }

    /**
     * The answer may not even name a stage the order has not reached: somebody reading quickly sees
     * "delivered" in "I cannot confirm it was delivered" and goes to look at the door.
     */
    static boolean namesAStageNotReached(String text, Order order) {
        boolean delivered = order.status() == OrderStatus.DELIVERED;
        boolean pickedUp = delivered || order.status() == OrderStatus.PICKED_UP;
        boolean cancelled = order.status() == OrderStatus.CANCELLED;
        return (!delivered && DELIVERED.matcher(text).find())
                || (!pickedUp && PICKED_UP.matcher(text).find())
                || (!cancelled && CANCELLED.matcher(text).find());
    }

    // English, then Hindi in Latin letters ("deliver ho gaya hai"), then Hindi in its own script.
    private static final Pattern DELIVERED = stage("\\bdelivered\\b"
            + "|\\b(deliver|pahu(n)?ch|mil)( ho)? (gay[aei]|chuk[aei])\\b|डिलीवर|डिलिवर|पहु[ँं]च (गया|गई|चुका|चुकी)|मिल (गया|चुका)");
    private static final Pattern PICKED_UP = stage("\\b(picked[ _]up|on (the|its) way|out for delivery)\\b"
            + "|\\bpick(ed)?[ -]?up( kar)?( ho| liya)? (gay[aei]|chuk[aei]|hai)\\b|\\braste me|पिक ?-?अप|रास्ते में");
    private static final Pattern CANCELLED = stage("\\bcancell?ed\\b|\\bcancel( ho| kar)? (gay[aei]|chuk[aei]|diya)\\b|कैंसल|कैंसिल|रद्द");

    private static Pattern stage(String names) {
        return Pattern.compile(names, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    /** Money is said to be back only when it is. */
    static boolean promisesARefund(String text, RefundService.State refund) {
        return refund != RefundService.State.SENT && REFUNDED.matcher(text).find();
    }

    private static final Pattern REFUNDED = stage("\\brefunded\\b|\\b(refund|money) (has been|was|is) (sent|returned|processed|issued|completed|done)\\b"
            + "|\\brefund( kar)?( ho| mil| bhej)?( diya)? (gay[aei]|chuk[aei])\\b|रिफंड (हो|मिल|भेज|कर)( दिया)? (गया|चुका)"
            + "|\\bpais[ae] (wapas|vapas|wapis)( aa| bhej| kar| mil| ho)?( diy[ae])? (gay[aei]|chuk[aei]|diy[ae])\\b"
            + "|पैस[ाे] वापस( आ| भेज| कर| मिल| हो)?( दिय[ाे]| दिए)? (गया|गए|चुका|चुके|दिया|दिए)");

    private static final Pattern MINUTES = Pattern.compile("(\\d+)\\s*-?\\s*(min|मिनट|मिनिट)");

    /** The model may only quote a number of minutes that a tool actually returned. */
    static boolean minutesComeFromTools(String text, Set<Long> allowed) {
        var found = MINUTES.matcher(text.toLowerCase(Locale.ROOT));
        while (found.find()) {
            if (found.group(1).length() > 9 || !allowed.contains(Long.parseLong(found.group(1)))) return false;
        }
        return true;
    }
}
