package com.tomato.rider;

import com.tomato.auth.AuthUser;
import com.tomato.auth.Role;
import com.tomato.common.Point;
import com.tomato.dispatch.OfferService;
import com.tomato.order.OrderController;
import com.tomato.tracking.TrackingHub;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Riders")
@RequestMapping("/api/riders/{id}")
public class RiderController {
    private final LocationStore locations;
    private final OfferService offers;
    private final TrackingHub tracking;
    private final OrderController orderViews;

    public RiderController(LocationStore locations, OfferService offers, TrackingHub tracking, OrderController orderViews) {
        this.locations = locations;
        this.offers = offers;
        this.tracking = tracking;
        this.orderViews = orderViews;
    }

    @Operation(summary = "Report the rider's position", description = "Send it every 5 seconds. After 60 silent seconds the rider is offline.")
    @PostMapping("/location")
    Map<String, Object> location(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user,
                                 @PathVariable UUID id, @Valid @RequestBody Point at) {
        self(user, id);
        locations.ping(id, at);
        tracking.riderMoved(id, at);
        return Map.of("online", true);
    }

    @Operation(summary = "Open offers for this rider", description = "An offer is open for 30 seconds, then the next rider is asked.")
    @GetMapping("/offers")
    Map<String, List<OfferService.Offer>> offers(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user,
                                                 @PathVariable UUID id) {
        self(user, id);
        return Map.of("offers", offers.pendingFor(id));
    }

    @Operation(summary = "Accept an offer", description = "Repeating it is harmless. 409 OFFER_EXPIRED after the 30 seconds.")
    @PostMapping("/offers/{offerId}/accept")
    OrderController.View accept(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user,
                                @PathVariable UUID id, @PathVariable UUID offerId) {
        self(user, id);
        return orderViews.view(offers.accept(id, offerId));
    }

    private static void self(AuthUser user, UUID riderId) {
        user.require(Role.RIDER);
        user.requireSelf(riderId);
    }
}
