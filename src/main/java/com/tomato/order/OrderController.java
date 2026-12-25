package com.tomato.order;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.tomato.auth.AuthUser;
import com.tomato.common.Point;
import com.tomato.rider.LocationStore;
import com.tomato.tracking.Eta;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
public class OrderController {
    public record StatusChange(@NotNull OrderStatus status) {}

    public record View(UUID id, OrderStatus status, BigDecimal total, boolean paid, UUID restaurantId,
                       UUID customerId, UUID riderId, @JsonRawValue String items, Point drop, Instant createdAt,
                       Point riderLocation, Long etaSeconds, List<OrderRepository.Event> timeline) {}

    private final OrderService service;
    private final OrderRepository orders;
    private final LocationStore locations;

    public OrderController(OrderService service, OrderRepository orders, LocationStore locations) {
        this.service = service;
        this.orders = orders;
        this.locations = locations;
    }

    @PostMapping
    ResponseEntity<View> create(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user,
                                @Parameter(required = true, description = "1-200 characters; reuse it when retrying")
                                @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                @Valid @RequestBody OrderService.NewOrder body) {
        var created = service.create(user, key, body);
        return ResponseEntity.status(created.fresh() ? HttpStatus.CREATED : HttpStatus.OK).body(view(created.order()));
    }

    @PostMapping("/{id}/status")
    View changeStatus(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user,
                      @PathVariable UUID id, @Valid @RequestBody StatusChange body) {
        return view(service.changeStatus(user, id, body.status()));
    }

    @GetMapping("/{id}")
    View get(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user, @PathVariable UUID id) {
        return view(service.visibleTo(user, id));
    }

    public View view(Order o) {
        Point rider = o.riderId() == null || o.status().isFinal() ? null : locations.positionOf(o.riderId());
        return new View(o.id(), o.status(), o.total(), o.paid(), o.restaurantId(), o.customerId(), o.riderId(),
                o.itemsJson(), o.drop(), o.createdAt(), rider, Eta.seconds(o, rider), orders.events(o.id()));
    }
}
