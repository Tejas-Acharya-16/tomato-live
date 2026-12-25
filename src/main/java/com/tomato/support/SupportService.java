package com.tomato.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.common.ApiException;
import com.tomato.order.Order;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderService;
import com.tomato.order.OrderStatus;
import com.tomato.payment.RefundService;
import com.tomato.rider.LocationStore;
import com.tomato.tracking.EtaService;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class SupportService {
    public record Answer(String answer, UUID orderId, String status, String delayReason,
                         List<String> toolCalls, String source) {}

    private static final Logger log = LoggerFactory.getLogger(SupportService.class);
    private static final List<String> TOOLS = List.of("get_order_status", "get_order_timeline", "get_delay_reason");
    // For the whole conversation. After this the customer gets the template answer instead.
    private static final Duration PATIENCE = Duration.ofSeconds(12);
    private static final String PROMPT = """
            You are a food delivery support agent. Call the tools to read the order before answering.
            State only facts returned by the tools. Never guess a status, time or cause.
            If the tools do not show something, say you do not know it.
            Talk like a helpful person: answer the question first, in everyday words, in at most three sentences.
            Say what stage the order is in, but do not list the stages before it unless you are asked. Never name a
            later stage, not even to deny it: say when the order will arrive, not when it will be delivered.
            Instead of "0 minutes ago" say "just now". Answer in the language and script of the question. If it
            mixes Hindi and English in Latin letters, do the same.
            """;

    private final OrderService orderService;
    private final OrderRepository orders;
    private final LocationStore locations;
    private final EtaService etas;
    private final RefundService refunds;
    private final LlmClient llm;
    private final ObjectMapper json;

    public SupportService(OrderService orderService, OrderRepository orders, LocationStore locations, EtaService etas,
                          RefundService refunds,
                          LlmClient llm, ObjectMapper json) {
        this.orderService = orderService;
        this.orders = orders;
        this.locations = locations;
        this.etas = etas;
        this.refunds = refunds;
        this.llm = llm;
        this.json = json;
    }

    public Answer ask(AuthUser user, String question, UUID orderId) {
        user.require(Role.CUSTOMER, Role.ADMIN);
        // The order is chosen and authorised here, never by the model, so a crafted question
        // cannot make a tool read somebody else's order.
        Order order = orderId != null
                ? orderService.visibleTo(user, orderId)
                : orders.latestFor(user.id()).orElseThrow(() -> ApiException.notFound("Order"));
        var delay = DelayClassifier.classify(order, orders.events(order.id()), Instant.now());

        if (llm.configured()) {
            try {
                List<String> called = new ArrayList<>();
                Set<Long> minutes = new HashSet<>();
                String text = converse(question, order, delay, called, minutes);
                if (!called.isEmpty() && !text.isBlank() && !namesAStageNotReached(text, order)
                        && !promisesARefund(text, refunds.stateOf(order)) && minutesComeFromTools(text, minutes)) {
                    return answer(text, order, delay, called, "llm");
                }
                log.warn("Discarded an ungrounded LLM answer for order {}: {}", order.id(), text);
            } catch (IOException e) {
                log.warn("LLM unavailable: {}", e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // The template states the same facts these two tools return.
        return answer(template(order, delay), order, delay, List.of("get_order_status", "get_delay_reason"), "template");
    }

    private String converse(String question, Order order, DelayClassifier.Delay delay, List<String> called,
                            Set<Long> minutes) throws IOException, InterruptedException {
        ArrayNode messages = json.createArrayNode();
        messages.addObject().put("role", "system").put("content", PROMPT);
        messages.addObject().put("role", "user").put("content", question);

        Instant deadline = Instant.now().plus(PATIENCE);
        // A model may ask for the tools one at a time, and still needs a turn to answer after the last one.
        for (int round = 0; round <= TOOLS.size(); round++) {
            JsonNode reply = chat(messages, deadline);
            JsonNode calls = reply.path("tool_calls");
            if (calls.isEmpty()) return reply.path("content").asText("");
            messages.add(reply); // echoed unchanged; some models attach signatures that must come back
            for (JsonNode call : calls) {
                String name = call.path("function").path("name").asText();
                called.add(name);
                messages.addObject().put("role", "tool")
                        .put("tool_call_id", call.path("id").asText())
                        .put("content", runTool(name, order, delay, minutes));
            }
        }
        throw new IOException("the model kept asking for tools");
    }

    private JsonNode chat(ArrayNode messages, Instant deadline) throws IOException, InterruptedException {
        try {
            return llm.chat(messages, toolSchemas(), timeLeft(deadline));
        } catch (LlmClient.Busy e) {
            Thread.sleep(500);
            return llm.chat(messages, toolSchemas(), timeLeft(deadline));
        }
    }

    private static Duration timeLeft(Instant deadline) throws IOException {
        Duration left = Duration.between(Instant.now(), deadline);
        if (!left.isPositive()) throw new IOException("the model took too long");
        return left;
    }

    /** Every number of minutes a tool hands to the model is also remembered in {@code minutes}. */
    private String runTool(String name, Order order, DelayClassifier.Delay delay, Set<Long> minutes) {
        ObjectNode out = json.createObjectNode();
        switch (name) {
            case "get_order_status" -> {
                var rider = order.riderId() == null ? null : locations.positionOf(order.riderId());
                out.put("status", inWords(order.status().name())).put("paid", order.paid())
                        .put("rider_assigned", order.riderId() != null).put("total_in_rupees", order.total());
                var refund = refunds.stateOf(order);
                if (refund != null) out.put("refund", refund == RefundService.State.SENT ? "sent to the customer" : "being sent");
                Long eta = etas.seconds(order, rider);
                if (eta != null) {
                    out.put("eta_minutes", Math.max(1, eta / 60));
                    minutes.add(Math.max(1, eta / 60));
                }
            }
            case "get_order_timeline" -> {
                ArrayNode timeline = out.putArray("timeline");
                for (var e : orders.events(order.id())) {
                    // "Minutes ago", not a clock time: the model does not know the customer's time zone.
                    long ago = Duration.between(e.at(), Instant.now()).toMinutes();
                    timeline.addObject().put("status", inWords(e.status())).put("note", e.note()).put("minutes_ago", ago);
                    minutes.add(ago);
                }
            }
            case "get_delay_reason" -> {
                out.put("reason", delay.reason().name())
                        .put("minutes_in_current_stage", delay.minutesInStage())
                        .put("explanation", delay.explanation());
                minutes.add(delay.minutesInStage());
            }
            default -> out.put("error", "unknown tool");
        }
        return out.toString();
    }

    /** The model repeats what it reads, and a customer should not see PICKED_UP. */
    private static String inWords(String status) {
        return status.toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private ArrayNode toolSchemas() {
        ArrayNode tools = json.createArrayNode();
        String[] descriptions = {"Current status, payment, rider and ETA of the customer's order",
                "How many minutes ago each step of the order happened", "Why the order is late, if it is"};
        for (int i = 0; i < TOOLS.size(); i++) {
            // No "parameters" at all: the tools take none, and some providers reject an empty object schema.
            tools.addObject().put("type", "function").putObject("function")
                    .put("name", TOOLS.get(i)).put("description", descriptions[i]);
        }
        return tools;
    }

    /**
     * A second line of defence. The answer may not even name a stage the order has not reached: somebody
     * reading quickly sees "delivered" in "I cannot confirm it was delivered" and goes to look at the door.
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

    private String template(Order order, DelayClassifier.Delay delay) {
        var rider = order.riderId() == null ? null : locations.positionOf(order.riderId());
        Long eta = etas.seconds(order, rider);
        String text = "Your order is " + order.status().name().replace('_', ' ') + ".";
        if (delay.reason() != DelayClassifier.Reason.ON_TIME && delay.reason() != DelayClassifier.Reason.NOT_ACTIVE) {
            text += " It is late because " + delay.explanation() + " (" + delay.minutesInStage() + " minutes so far).";
        } else if (delay.reason() == DelayClassifier.Reason.ON_TIME) {
            text += " It is on time.";
        }
        var refund = refunds.stateOf(order);
        if (refund != null) {
            text += " Your refund of ₹" + order.total() + (refund == RefundService.State.SENT ? " has been sent." : " is being sent.");
        }
        if (eta != null) text += " Estimated arrival in about " + Math.max(1, eta / 60) + " minutes.";
        return text;
    }

    private static Answer answer(String text, Order order, DelayClassifier.Delay delay, List<String> calls, String source) {
        // status and delay_reason come from the database, whatever the model wrote.
        return new Answer(text, order.id(), order.status().name(), delay.reason().name(), calls, source);
    }
}
