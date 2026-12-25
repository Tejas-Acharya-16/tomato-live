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
import com.tomato.rider.LocationStore;
import com.tomato.tracking.Eta;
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
            If the tools do not show something, say you do not know it. Answer in at most three sentences.
            Instead of "0 minutes ago" say "just now". Answer in the language of the question.
            """;

    private final OrderService orderService;
    private final OrderRepository orders;
    private final LocationStore locations;
    private final LlmClient llm;
    private final ObjectMapper json;

    public SupportService(OrderService orderService, OrderRepository orders, LocationStore locations,
                          LlmClient llm, ObjectMapper json) {
        this.orderService = orderService;
        this.orders = orders;
        this.locations = locations;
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
                if (!called.isEmpty() && !text.isBlank() && !contradicts(text, order) && minutesComeFromTools(text, minutes)) {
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
        for (int round = 0; round < 3; round++) {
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
        return "";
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
                out.put("status", order.status().name()).put("paid", order.paid())
                        .put("rider_assigned", order.riderId() != null);
                Long eta = Eta.seconds(order, rider);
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
                    timeline.addObject().put("status", e.status()).put("note", e.note()).put("minutes_ago", ago);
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

    /** A second line of defence: reject text that claims a stage the order has not reached. */
    static boolean contradicts(String text, Order order) {
        String status = order.status().name();
        boolean delivered = status.equals("DELIVERED");
        if (!delivered && claims(text, "delivered")) return true;
        if (!delivered && !status.equals("PICKED_UP")
                && (claims(text, "picked up") || claims(text, "on (the|its) way") || claims(text, "out for delivery"))) {
            return true;
        }
        return !status.equals("CANCELLED") && claims(text, "cancell?ed");
    }

    private static final Pattern MINUTES = Pattern.compile("(\\d+)\\s*-?\\s*min");

    /** The model may only quote a number of minutes that a tool actually returned. */
    static boolean minutesComeFromTools(String text, Set<Long> allowed) {
        var found = MINUTES.matcher(text.toLowerCase(Locale.ROOT));
        while (found.find()) {
            if (found.group(1).length() > 9 || !allowed.contains(Long.parseLong(found.group(1)))) return false;
        }
        return true;
    }

    // "Once it is picked up, ..." and "I cannot confirm it was delivered" claim nothing, up to the next comma or "but".
    private static final Pattern CONDITION = Pattern.compile(
            "\\b(once|when|until|if|as soon as|(cannot|can't|can not|unable to) (confirm|say|tell you))\\b((?!\\bbut\\b)[^.,;!?])*");

    /** True for "has been X", "was X", "is X"; not for "will be X", "has not been X" or "once it is X". */
    private static boolean claims(String text, String stage) {
        String stated = CONDITION.matcher(text.toLowerCase(Locale.ROOT)).replaceAll(" ").replace("not been", "not");
        return Pattern.compile("\\b(is|was|has been|have been|been)\\s+(already\\s+|just\\s+)?" + stage + "\\b")
                .matcher(stated).find();
    }

    private String template(Order order, DelayClassifier.Delay delay) {
        var rider = order.riderId() == null ? null : locations.positionOf(order.riderId());
        Long eta = Eta.seconds(order, rider);
        String text = "Your order is " + order.status().name().replace('_', ' ') + ".";
        if (delay.reason() != DelayClassifier.Reason.ON_TIME && delay.reason() != DelayClassifier.Reason.NOT_ACTIVE) {
            text += " It is late because " + delay.explanation() + " (" + delay.minutesInStage() + " minutes so far).";
        } else if (delay.reason() == DelayClassifier.Reason.ON_TIME) {
            text += " It is on time.";
        }
        if (eta != null) text += " Estimated arrival in about " + Math.max(1, eta / 60) + " minutes.";
        return text;
    }

    private static Answer answer(String text, Order order, DelayClassifier.Delay delay, List<String> calls, String source) {
        // status and delay_reason come from the database, whatever the model wrote.
        return new Answer(text, order.id(), order.status().name(), delay.reason().name(), calls, source);
    }
}
