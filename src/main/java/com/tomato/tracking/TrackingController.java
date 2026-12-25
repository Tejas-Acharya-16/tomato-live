package com.tomato.tracking;

import com.tomato.auth.AuthUser;
import com.tomato.order.OrderService;
import io.swagger.v3.oas.annotations.Parameter;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class TrackingController {
    private final OrderService orders;
    private final TrackingHub hub;

    public TrackingController(OrderService orders, TrackingHub hub) {
        this.orders = orders;
        this.hub = hub;
    }

    @GetMapping(value = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter track(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user, @PathVariable UUID id) {
        orders.visibleTo(user, id);
        return hub.subscribe(id);
    }
}
