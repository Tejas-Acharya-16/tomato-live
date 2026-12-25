package com.tomato.tracking;

import com.tomato.auth.AuthUser;
import com.tomato.order.OrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@Tag(name = "Orders")
public class TrackingController {
    private final OrderService orders;
    private final TrackingHub hub;

    public TrackingController(OrderService orders, TrackingHub hub) {
        this.orders = orders;
        this.hub = hub;
    }

    @Operation(summary = "Follow an order live (Server-Sent Events)", description = """
            Sends the current state at once, then one message per change until the order is final. Browsers may pass
            the token as `?token=`, because EventSource cannot set headers. `type` is `status` or `location`:

                data: {"type":"location","order_id":"...","status":"PICKED_UP","rider_id":"...",
                       "rider_location":{"lat":12.97,"lng":77.59},"eta_seconds":240}
            """)
    @GetMapping(value = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter track(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user, @PathVariable UUID id) {
        orders.visibleTo(user, id);
        return hub.subscribe(id);
    }
}
