package com.tomato.order;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.tomato.auth.AuthUser;
import com.tomato.common.Point;
import com.tomato.payment.RefundService;
import com.tomato.rider.LocationStore;
import com.tomato.tracking.EtaService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Orders")
@RequestMapping("/api/orders")
public class OrderController {
    public record StatusChange(@Schema(example = "ACCEPTED") @JsonAlias({"new_status", "newStatus", "state"})
                               @NotNull OrderStatus status) {}

    public record View(UUID id, OrderStatus status, BigDecimal total, boolean paid,
                       @Schema(description = "Paid, cancelled, and the money is not on its way back yet") boolean refundDue,
                       @Schema(description = "null, PENDING or SENT") RefundService.State refund, UUID restaurantId,
                       UUID customerId, UUID riderId, @JsonRawValue String items, Point drop, Instant createdAt,
                       Point riderLocation, Long etaSeconds, List<OrderRepository.Event> timeline) {}

    /** One line of the list. The rider's position and the ETA are only in the single order. */
    public record Row(UUID id, OrderStatus status, BigDecimal total, boolean paid, UUID restaurantId, UUID customerId,
                      UUID riderId, Instant createdAt) {}

    public record Page(List<Row> orders, @Schema(description = "Pass it as `before` to get the next page; null on the last page") UUID next) {}

    private final OrderService service;
    private final OrderRepository orders;
    private final LocationStore locations;
    private final EtaService etas;
    private final RefundService refunds;

    public OrderController(OrderService service, OrderRepository orders, LocationStore locations, EtaService etas,
                           RefundService refunds) {
        this.service = service;
        this.orders = orders;
        this.locations = locations;
        this.etas = etas;
        this.refunds = refunds;
    }

    @Operation(summary = "Place an order (customer)", description = "201 for a new order. Repeating the request with the"
            + " same Idempotency-Key returns the same order with 200; the same key with another body is 422.")
    @PostMapping
    ResponseEntity<View> create(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user,
                                @Parameter(required = true, description = "1-200 characters; reuse it when retrying")
                                @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                @Valid @RequestBody OrderService.NewOrder body) {
        var created = service.create(user, key, body);
        return ResponseEntity.status(created.fresh() ? HttpStatus.CREATED : HttpStatus.OK).body(view(created.order()));
    }

    @Operation(summary = "Move an order to its next status", description = """
            PLACED > ACCEPTED > READY (restaurant) > PICKED_UP > DELIVERED (assigned rider). ACCEPTED needs a
            successful payment first. CANCELLED: the customer while PLACED, the restaurant until pickup.
            An admin may do any legal step. An illegal step is 409.""")
    @PostMapping("/{id}/status")
    View changeStatus(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user,
                      @PathVariable UUID id, @Valid @RequestBody StatusChange body) {
        return view(service.changeStatus(user, id, body.status()));
    }

    @Operation(summary = "My orders", description = "Newest first. A customer, restaurant or rider sees their own, an admin sees all.")
    @GetMapping
    Page list(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user,
              @RequestParam(required = false) OrderStatus status,
              @Parameter(description = "`next` of the page before") @RequestParam(required = false) UUID before,
              @Parameter(description = "1-100") @RequestParam(defaultValue = "20") int limit) {
        List<Row> rows = service.list(user, status, before, limit).stream()
                .map(o -> new Row(o.id(), o.status(), o.total(), o.paid(), o.restaurantId(), o.customerId(), o.riderId(), o.createdAt()))
                .toList();
        return new Page(rows, rows.size() < limit ? null : rows.get(limit - 1).id());
    }

    @Operation(summary = "Read an order", description = "For its customer, restaurant and assigned rider, and for admins.")
    @GetMapping("/{id}")
    View get(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user, @PathVariable UUID id) {
        return view(service.visibleTo(user, id));
    }

    public View view(Order o) {
        Point rider = o.riderId() == null || o.status().isFinal() ? null : locations.positionOf(o.riderId());
        RefundService.State refund = refunds.stateOf(o);
        return new View(o.id(), o.status(), o.total(), o.paid(),
                refund == RefundService.State.PENDING, refund, o.restaurantId(), o.customerId(), o.riderId(),
                o.itemsJson(), o.drop(), o.createdAt(), rider, etas.seconds(o, rider), orders.events(o.id()));
    }
}
