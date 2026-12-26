package com.tomato.eval;

import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.UserService;
import com.tomato.common.Point;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Test hook from the problem statement. Exists only when EVAL_ENABLED=true. */
@RestController
@Tag(name = "Test hooks")
@ConditionalOnProperty(name = "app.eval-enabled", havingValue = "true")
public class EvalController {
    @Schema(name = "TestActorsRequest")
    public record Request(@Min(0) @Max(1000) int riders, @Min(0) @Max(1000) int restaurants,
                          @Min(0) @Max(1000) int customers, @Valid Point near,
                          @Schema(nullable = true) @Min(1) @Max(10) Integer riderCapacity) {}

    private static final Point BENGALURU = new Point(12.9716, 77.5946);

    public record Actor(UUID id, String token) {}

    public record RiderActor(UUID id, String token, int capacity) {}

    @Schema(name = "TestActors")
    public record Response(List<RiderActor> riders, List<Actor> restaurants, List<Actor> customers) {}

    private final UserService users;
    private final JwtService jwt;

    public EvalController(UserService users, JwtService jwt) {
        this.users = users;
        this.jwt = jwt;
    }

    @Operation(summary = "Create test accounts", description = "Restaurants stand exactly at `near` (the centre of Bengaluru if left out), customers within"
            + " 600 m. Riders are offline until their first location ping.")
    @PostMapping("/api/eval/actors")
    Response actors(@Valid @RequestBody Request body) {
        Point near = body.near() == null ? BENGALURU : body.near();
        int capacity = body.riderCapacity() == null ? 2 : body.riderCapacity();
        List<RiderActor> riders = new ArrayList<>();
        for (int i = 0; i < body.riders(); i++) {
            // Riders have no location yet: they are offline until their first ping.
            UUID id = users.create(Role.RIDER, "eval-rider-" + i, null, null, null, capacity);
            riders.add(new RiderActor(id, jwt.issue(id, Role.RIDER), capacity));
        }
        return new Response(riders, make(Role.RESTAURANT, body.restaurants(), near, 0),
                make(Role.CUSTOMER, body.customers(), near, 0.005));
    }

    /** Restaurants stand exactly at {@code near}: it is the only place a test knows, so "nearest" must mean nearest to it. */
    private List<Actor> make(Role role, int count, Point near, double spread) {
        List<Actor> actors = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            var random = ThreadLocalRandom.current();
            Point at = new Point(near.lat() + (random.nextDouble() - 0.5) * 2 * spread,
                    near.lng() + (random.nextDouble() - 0.5) * 2 * spread);
            UUID id = users.create(role, "eval-" + role.name().toLowerCase() + "-" + i, null, null, at, 0);
            actors.add(new Actor(id, jwt.issue(id, role)));
        }
        return actors;
    }
}
