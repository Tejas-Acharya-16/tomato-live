package com.tomato.support;

import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.order.OrderRepository;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SupportController {
    public record Ask(@NotBlank @Size(max = 500) String question, UUID orderId) {}

    public record OpsDelay(UUID orderId, String status, String reason, long minutesInStage) {}

    private final SupportService support;
    private final OrderRepository orders;

    public SupportController(SupportService support, OrderRepository orders) {
        this.support = support;
        this.orders = orders;
    }

    @PostMapping("/api/support/ask")
    SupportService.Answer ask(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user,
                              @Valid @RequestBody Ask body) {
        return support.ask(user, body.question(), body.orderId());
    }

    /** Delay reasons across open orders, for the operations team. */
    @GetMapping("/api/ops/delays")
    List<OpsDelay> delays(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user) {
        user.require(Role.ADMIN);
        Instant now = Instant.now();
        return orders.unfinished(200).stream()
                .map(o -> {
                    var d = DelayClassifier.classify(o, orders.events(o.id()), now);
                    return new OpsDelay(o.id(), o.status().name(), d.reason().name(), d.minutesInStage());
                })
                .filter(d -> !d.reason().equals(DelayClassifier.Reason.ON_TIME.name()))
                .toList();
    }
}
