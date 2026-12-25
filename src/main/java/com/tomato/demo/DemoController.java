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
import com.tomato.order.OrderStatus;
import com.tomato.payment.PaymentController;
import com.tomato.payment.SignatureVerifier;
import io.swagger.v3.oas.annotations.Hidden;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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

    public record Session(String area, List<Actor> restaurants, Actor customer, List<Actor> riders) {}

    private record Spot(String name, Point at) {}

    // Riders of one visitor stay online for a minute and could be offered the next visitor's order. So each
    // session gets the next area, all further apart than dispatch can reach, and none in a city centre.
    private static final List<Spot> AREAS = List.of(
            new Spot("Whitefield, Bengaluru", new Point(12.9698, 77.7500)),
            new Spot("Gachibowli, Hyderabad", new Point(17.4401, 78.3489)),
            new Spot("Hinjewadi, Pune", new Point(18.5913, 73.7389)),
            new Spot("Sholinganallur, Chennai", new Point(12.9010, 80.2200)),
            new Spot("Sector 62, Noida", new Point(28.6270, 77.3650)),
            new Spot("Kakkanad, Kochi", new Point(10.0159, 76.3419)),
            new Spot("Electronic City, Bengaluru", new Point(12.8452, 77.6602)),
            new Spot("Salt Lake, Kolkata", new Point(22.5800, 88.4150)),
            new Spot("Vijayanagar, Mysuru", new Point(12.3375, 76.6100)),
            new Spot("Yelahanka, Bengaluru", new Point(13.1007, 77.5963)));
    // Distances from the centre of the area, in degrees (0.001 is about 110 m).
    private static final Spot CUSTOMER = new Spot("Demo customer", new Point(-0.0113, -0.0026));
    private static final List<Spot> RESTAURANTS = List.of(
            new Spot("Spice Route Kitchen", new Point(0.0, 0.0)),
            new Spot("Udupi Corner", new Point(0.0072, 0.0078)),
            new Spot("Biryani Junction", new Point(-0.0064, 0.0096)),
            new Spot("Chaat Street", new Point(0.0031, -0.0104)));
    private static final List<Spot> RIDERS = List.of(
            new Spot("Ravi", new Point(0.0022, 0.0012)),
            new Spot("Imran", new Point(-0.0031, 0.0054)),
            new Spot("Divya", new Point(0.0069, -0.0041)),
            new Spot("Sanjay", new Point(0.0098, 0.0034)),
            new Spot("Meera", new Point(0.0046, 0.0121)),
            new Spot("Arjun", new Point(-0.0087, 0.0049)),
            new Spot("Farah", new Point(-0.0051, 0.0138)),
            new Spot("Kiran", new Point(-0.0036, -0.0063)),
            new Spot("Joseph", new Point(0.0008, -0.0142)),
            new Spot("Lakshmi", new Point(0.0091, -0.0118)),
            new Spot("Vikram", new Point(-0.0094, -0.0095)),
            new Spot("Nisha", new Point(0.0024, 0.0067)));

    // In Redis, because the next request of the same visitor may reach the other server.
    private static final String SESSIONS = "demo:sessions";
    private static final String CUSTOMER_KEY = "demo:customer:";
    private static final String AREA_KEY = "demo:area:";
    private static final int VISITORS_REMEMBERED = 5;
    private static final Duration ABANDONED_AFTER = Duration.ofSeconds(30);

    private final StringRedisTemplate redis;
    private final UserService users;
    private final JwtService jwt;
    private final OrderService orders;
    private final PaymentController payments;
    private final ObjectMapper json;
    private final String secret;

    public DemoController(StringRedisTemplate redis, UserService users, JwtService jwt, OrderService orders,
                          PaymentController payments, ObjectMapper json, @Value("${app.webhook-secret}") String secret) {
        this.redis = redis;
        this.users = users;
        this.jwt = jwt;
        this.orders = orders;
        this.payments = payments;
        this.json = json;
        this.secret = secret;
    }

    /** Fresh accounts for one visitor: a single restaurant with three riders, or four with twelve for the rush. */
    @PostMapping("/session")
    Session session(@RequestParam(defaultValue = "false") boolean rush) {
        Spot area = AREAS.get((int) (redis.opsForValue().increment(SESSIONS) % AREAS.size()));
        cancelAbandoned(area);
        Actor customer = actor(area, Role.CUSTOMER, CUSTOMER, 0);
        redis.opsForValue().set(CUSTOMER_KEY + customer.id(), "1", Duration.ofHours(1));
        redis.opsForList().leftPush(AREA_KEY + area.name(), customer.id().toString());
        redis.opsForList().trim(AREA_KEY + area.name(), 0, VISITORS_REMEMBERED - 1);
        return new Session(area.name(),
                RESTAURANTS.stream().limit(rush ? 4 : 1).map(r -> actor(area, Role.RESTAURANT, r, 0)).toList(),
                customer,
                RIDERS.stream().limit(rush ? 12 : 3).map(r -> actor(area, Role.RIDER, r, 2)).toList());
    }

    /** Sends one signed payment event through the real webhook, then sends the same event again. */
    @PostMapping("/pay/{orderId}")
    Map<String, Object> pay(@RequestAttribute("user") AuthUser user, @PathVariable UUID orderId)
            throws JsonProcessingException {
        user.require(Role.CUSTOMER);
        // Only customers made here may use the stand-in provider, so no other order can be marked paid with it.
        if (!redis.hasKey(CUSTOMER_KEY + user.id())) throw ApiException.forbidden();
        Order order = orders.visibleTo(user, orderId);
        byte[] body = json.writeValueAsBytes(Map.of("id", "demo_" + UUID.randomUUID(), "type", "payment.succeeded",
                "data", Map.of("order_id", order.id(), "amount", order.total())));
        String signature = SignatureVerifier.header(secret, Instant.now().getEpochSecond(), body);
        return Map.of("first", payments.webhook(signature, body), "replay", payments.webhook(signature, body));
    }

    /**
     * A visitor who closes the page in the middle of a rush leaves orders that wait for a rider. They would be
     * offered to the riders of the next visitor here, who does not know them, and block those riders for 30 s each.
     */
    private void cancelAbandoned(Spot area) {
        Instant before = Instant.now().minus(ABANDONED_AFTER);
        for (String id : redis.opsForList().range(AREA_KEY + area.name(), 0, -1)) {
            AuthUser gone = new AuthUser(UUID.fromString(id), Role.CUSTOMER);
            for (Order order : orders.list(gone, OrderStatus.READY, null, 100)) {
                if (order.riderId() != null || order.changedAt().isAfter(before)) continue;
                try {
                    // Food that is ready can be cancelled by the restaurant only.
                    orders.changeStatus(new AuthUser(order.restaurantId(), Role.RESTAURANT), order.id(), OrderStatus.CANCELLED);
                } catch (ApiException raced) {
                    // A rider took it, or another server cancelled it, a moment ago. Either way it is settled.
                }
            }
        }
    }

    private Actor actor(Spot area, Role role, Spot spot, int capacity) {
        Point at = new Point(area.at().lat() + spot.at().lat(), area.at().lng() + spot.at().lng());
        // A rider has no position until its first ping, which the page sends.
        UUID id = users.create(role, spot.name(), null, null, role == Role.RIDER ? null : at, capacity);
        return new Actor(id, jwt.issue(id, role), spot.name(), at);
    }
}
