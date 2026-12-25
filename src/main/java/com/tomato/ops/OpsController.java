package com.tomato.ops;

import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.dispatch.OfferService;
import com.tomato.dispatch.SurgeQueue;
import com.tomato.order.Order;
import com.tomato.order.OrderController;
import com.tomato.order.OrderRepository;
import com.tomato.support.DelayClassifier;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** For the operations team. Every call needs an admin token. */
@RestController
@Tag(name = "Operations (admin)")
@RequestMapping("/api/ops")
public class OpsController {
    public record OpsDelay(UUID orderId, String status, String reason, long minutesInStage) {}

    private final OrderRepository orders;
    private final SurgeQueue queue;
    private final OfferService offers;
    private final OrderController orderViews;
    private final LiveNumbers numbers;

    public OpsController(OrderRepository orders, SurgeQueue queue, OfferService offers, OrderController orderViews,
                         LiveNumbers numbers) {
        this.orders = orders;
        this.queue = queue;
        this.offers = offers;
        this.orderViews = orderViews;
        this.numbers = numbers;
    }

    @Operation(summary = "Is dispatch healthy right now?", description = "Queue, waiting orders and how fast orders get their first offer.")
    @GetMapping("/now")
    LiveNumbers.Now now(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user) {
        user.require(Role.ADMIN);
        return numbers.read();
    }

    @Operation(summary = "Waiting orders against online riders", description = "From 5 waiting orders `surge` is true and riders batch over a longer detour.")
    @GetMapping("/surge")
    SurgeQueue.State surge(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user) {
        user.require(Role.ADMIN);
        return queue.state();
    }

    @Operation(summary = "Late orders, each with a reason code")
    @GetMapping("/delays")
    List<OpsDelay> delays(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user) {
        user.require(Role.ADMIN);
        Instant now = Instant.now();
        List<Order> open = orders.unfinished(200);
        var timelines = orders.eventsOf(open.stream().map(Order::id).toList());
        return open.stream()
                .map(o -> {
                    var d = DelayClassifier.classify(o, timelines.getOrDefault(o.id(), List.of()), now);
                    return new OpsDelay(o.id(), o.status().name(), d.reason().name(), d.minutesInStage());
                })
                .filter(d -> !d.reason().equals(DelayClassifier.Reason.ON_TIME.name()))
                .toList();
    }

    @Operation(summary = "Take a ready order away from a rider who never came, and find another")
    @PostMapping("/orders/{id}/reassign")
    OrderController.View reassign(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user, @PathVariable UUID id) {
        user.require(Role.ADMIN);
        return orderViews.view(offers.takeBack(id));
    }
}
