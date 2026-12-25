package com.tomato.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.auth.UserService;
import com.tomato.common.Point;
import com.tomato.order.OrderService;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The whole tool-calling conversation, over HTTP, against a stand-in for the model. */
@SpringBootTest(properties = {"app.dispatch.enabled=false", "app.refunds.enabled=false", "app.llm.api-key=test-key"})
class SupportToolLoopTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<JsonNode> received = new CopyOnWriteArrayList<>();
    private static volatile int httpStatus;
    private static final AtomicInteger busyReplies = new AtomicInteger();
    private static volatile String finalText;
    private static volatile List<String> toolsWanted;
    private static HttpServer model;

    @Autowired UserService users;
    @Autowired OrderService orders;
    @Autowired SupportService support;

    @DynamicPropertySource
    static void startModel(DynamicPropertyRegistry registry) throws Exception {
        model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/chat/completions", exchange -> {
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            received.add(request);
            long toolsAnswered = request.path("messages").findValuesAsText("role").stream().filter("tool"::equals).count();
            String message = toolsAnswered >= toolsWanted.size()
                    ? "{\"role\":\"assistant\",\"content\":" + JSON.writeValueAsString(finalText) + "}"
                    : """
                    {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function",
                     "function":{"name":"%s","arguments":"{}"},
                     "extra_content":{"google":{"thought_signature":"keep-me"}}}]}""".formatted(toolsWanted.get((int) toolsAnswered));
            byte[] body = ("{\"choices\":[{\"message\":" + message + "}]}").getBytes(StandardCharsets.UTF_8);
            boolean busy = busyReplies.getAndUpdate(n -> Math.max(0, n - 1)) > 0;
            exchange.sendResponseHeaders(busy ? 503 : httpStatus, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        model.start();
        registry.add("app.llm.base-url", () -> "http://127.0.0.1:" + model.getAddress().getPort());
    }

    @AfterAll
    static void stopModel() {
        model.stop(0);
    }

    @BeforeEach
    void reset() {
        received.clear();
        httpStatus = 200;
        busyReplies.set(0);
        toolsWanted = List.of("get_order_status");
    }

    @Test
    void theModelReadsTheOrderThroughAToolAndThenAnswers() {
        finalText = "Your order is placed and is waiting for payment.";
        var answer = askAboutANewOrder();

        assertEquals("llm", answer.source());
        assertEquals(finalText, answer.answer());
        assertEquals(List.of("get_order_status"), answer.toolCalls());
        JsonNode messages = received.get(1).path("messages");
        assertEquals("keep-me", messages.path(2).path("tool_calls").path(0)
                .path("extra_content").path("google").path("thought_signature").asText());
        assertEquals("call_1", messages.path(3).path("tool_call_id").asText());
        assertTrue(messages.path(3).path("content").asText().contains("\"status\":\"PLACED\""));
    }

    @Test
    void anInventedAnswerIsReplacedByTheFacts() {
        finalText = "Good news, your order has been delivered!";
        var answer = askAboutANewOrder();
        assertEquals("template", answer.source());
        assertTrue(answer.answer().contains("PLACED"), answer.answer());
    }

    @Test
    void theCustomerStillGetsAnAnswerWhenTheModelIsDown() {
        httpStatus = 429;
        assertEquals("template", askAboutANewOrder().source());
    }

    @Test
    void theModelMayReadEveryToolOneAtATime() {
        finalText = "Your order is placed and is waiting for payment.";
        toolsWanted = List.of("get_order_status", "get_order_timeline", "get_delay_reason");
        var answer = askAboutANewOrder();
        assertEquals("llm", answer.source());
        assertEquals(toolsWanted, answer.toolCalls());
    }

    @Test
    void aBusyModelIsAskedOnceMore() {
        finalText = "Your order is placed.";
        busyReplies.set(1);
        assertEquals("llm", askAboutANewOrder().source());
        busyReplies.set(2);
        assertEquals("template", askAboutANewOrder().source());
    }

    private SupportService.Answer askAboutANewOrder() {
        Point here = new Point(-45.0, 80.0);
        UUID restaurant = users.create(Role.RESTAURANT, "rest", null, null, here, 0);
        AuthUser customer = new AuthUser(users.create(Role.CUSTOMER, "c", null, null, here, 0), Role.CUSTOMER);
        orders.create(customer, UUID.randomUUID().toString(),
                new OrderService.NewOrder(restaurant, null, BigDecimal.TEN, here));
        return support.ask(customer, "Where is my order?", null);
    }
}
