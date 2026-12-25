package com.tomato.eval;

import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.UserService;
import com.tomato.common.Point;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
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
@ConditionalOnProperty(name = "app.eval-enabled", havingValue = "true")
public class EvalController {
    public record Request(@Min(0) @Max(500) int riders, @Min(0) @Max(500) int restaurants,
                          @Min(0) @Max(500) int customers, @NotNull @Valid Point near,
                          @Min(1) @Max(10) Integer riderCapacity) {}

    public record Actor(UUID id, String token) {}

    public record RiderActor(UUID id, String token, int capacity) {}

    public record Response(List<RiderActor> riders, List<Actor> restaurants, List<Actor> customers) {}

    private final UserService users;
    private final JwtService jwt;

    public EvalController(UserService users, JwtService jwt) {
        this.users = users;
        this.jwt = jwt;
    }

    @PostMapping("/api/eval/actors")
    Response actors(@Valid @RequestBody Request body) {
        int capacity = body.riderCapacity() == null ? 2 : body.riderCapacity();
        List<RiderActor> riders = new ArrayList<>();
        for (int i = 0; i < body.riders(); i++) {
            // Riders have no location yet: they are offline until their first ping.
            UUID id = users.create(Role.RIDER, "eval-rider-" + i, null, null, null, capacity);
            riders.add(new RiderActor(id, jwt.issue(id, Role.RIDER), capacity));
        }
        return new Response(riders, make(Role.RESTAURANT, body.restaurants(), body.near()),
                make(Role.CUSTOMER, body.customers(), body.near()));
    }

    private List<Actor> make(Role role, int count, Point near) {
        List<Actor> actors = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            var random = ThreadLocalRandom.current();
            Point at = new Point(near.lat() + random.nextDouble(-0.01, 0.01), near.lng() + random.nextDouble(-0.01, 0.01));
            UUID id = users.create(role, "eval-" + role.name().toLowerCase() + "-" + i, null, null, at, 0);
            actors.add(new Actor(id, jwt.issue(id, role)));
        }
        return actors;
    }
}
