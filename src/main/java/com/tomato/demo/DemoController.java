package com.tomato.demo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.auth.AuthUser;
import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.UserService;
import com.tomato.common.ApiException;
import com.tomato.common.Point;
import com.tomato.order.Order;
import com.tomato.order.OrderService;
import com.tomato.payment.PaymentController;
import com.tomato.payment.SignatureVerifier;
import io.swagger.v3.oas.annotations.Hidden;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Backs the demo page. The page itself uses the normal API; these two calls supply what a browser
 * cannot have: fresh test accounts, and a stand-in payment provider that knows the webhook secret.
 * Exists only on test deployments (EVAL_ENABLED=true).
 */
@Hidden
@RestController
@RequestMapping("/api/demo")
@ConditionalOnProperty(name = "app.eval-enabled", havingValue = "true")
public class DemoController {
    public record Actor(UUID id, String token, String name, Point at) {}

    public record Session(Actor restaurant, Actor customer, List<Actor> riders) {}

    private record Spot(String name, Point at) {}

    // Fixed places in Indiranagar, Bengaluru, so the map looks the same every time.
    private static final Spot RESTAURANT = new Spot("Spice Route Kitchen", new Point(12.9719, 77.6412));
    private static final Spot CUSTOMER = new Spot("Demo customer", new Point(12.9606, 77.6386));
    private static final List<Spot> RIDERS = List.of(
            new Spot("Ravi", new Point(12.9741, 77.6424)),
            new Spot("Imran", new Point(12.9688, 77.6466)),
            new Spot("Divya", new Point(12.9788, 77.6371)));
    private static final int REMEMBERED = 500;

    private final UserService users;
    private final JwtService jwt;
    private final OrderService orders;
    private final PaymentController payments;
    private final ObjectMapper json;
    private final String secret;

    // Only customers made here may use the stand-in provider, so no other order can be marked paid with it.
    private final Set<UUID> demoCustomers = Collections.synchronizedSet(Collections.newSetFromMap(
            new LinkedHashMap<UUID, Boolean>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<UUID, Boolean> eldest) {
                    return size() > REMEMBERED;
                }
            }));

    public DemoController(UserService users, JwtService jwt, OrderService orders, PaymentController payments,
                          ObjectMapper json, @Value("${app.webhook-secret}") String secret) {
        this.users = users;
        this.jwt = jwt;
        this.orders = orders;
        this.payments = payments;
        this.json = json;
        this.secret = secret;
    }

    @PostMapping("/session")
    Session session() {
        Actor restaurant = actor(Role.RESTAURANT, RESTAURANT, 0);
        Actor customer = actor(Role.CUSTOMER, CUSTOMER, 0);
        demoCustomers.add(customer.id());
        return new Session(restaurant, customer, RIDERS.stream().map(r -> actor(Role.RIDER, r, 2)).toList());
    }

    /** Sends one signed payment event through the real webhook, then sends the same event again. */
    @PostMapping("/pay/{orderId}")
    Map<String, Object> pay(@RequestAttribute("user") AuthUser user, @PathVariable UUID orderId)
            throws JsonProcessingException {
        user.require(Role.CUSTOMER);
        if (!demoCustomers.contains(user.id())) throw ApiException.forbidden();
        Order order = orders.visibleTo(user, orderId);
        byte[] body = json.writeValueAsBytes(Map.of("id", "demo_" + UUID.randomUUID(), "type", "payment.succeeded",
                "data", Map.of("order_id", order.id(), "amount", order.total())));
        String signature = SignatureVerifier.header(secret, Instant.now().getEpochSecond(), body);
        return Map.of("first", payments.webhook(signature, body), "replay", payments.webhook(signature, body));
    }

    private Actor actor(Role role, Spot spot, int capacity) {
        // A rider has no position until its first ping, which the page sends.
        UUID id = users.create(role, spot.name(), null, null, role == Role.RIDER ? null : spot.at(), capacity);
        return new Actor(id, jwt.issue(id, role), spot.name(), spot.at());
    }
}
