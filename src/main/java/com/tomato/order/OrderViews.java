package com.tomato.order;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.tomato.common.Point;
import com.tomato.payment.RefundService;
import com.tomato.rider.LocationStore;
import com.tomato.tracking.EtaService;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** An order as the API shows it: what is stored, plus the rider's position, the ETA, the refund and the timeline. */
@Component
public class OrderViews {
    @Schema(name = "Order")
    public record View(UUID id, OrderStatus status, BigDecimal total, boolean paid,
                       @Schema(description = "Paid, cancelled, and the money is not on its way back yet") boolean refundDue,
                       @Schema(nullable = true, description = "null, PENDING or SENT") RefundService.State refund, UUID restaurantId,
                       UUID customerId, @Schema(nullable = true) UUID riderId,
                       @ArraySchema(schema = @Schema(implementation = OrderService.Item.class)) @JsonRawValue String items,
                       Point drop, Instant createdAt, Point riderLocation,
                       @Schema(nullable = true) Long etaSeconds, List<OrderRepository.Event> timeline) {}

    private final OrderRepository orders;
    private final LocationStore locations;
    private final EtaService etas;
    private final RefundService refunds;

    public OrderViews(OrderRepository orders, LocationStore locations, EtaService etas, RefundService refunds) {
        this.orders = orders;
        this.locations = locations;
        this.etas = etas;
        this.refunds = refunds;
    }

    public View of(Order o) {
        Point rider = o.riderId() == null || o.status().isFinal() ? null : locations.positionOf(o.riderId());
        RefundService.State refund = refunds.stateOf(o);
        return new View(o.id(), o.status(), o.total(), o.paid(),
                refund == RefundService.State.PENDING, refund, o.restaurantId(), o.customerId(), o.riderId(),
                o.itemsJson(), o.drop(), o.createdAt(), rider, etas.seconds(o, rider), orders.events(o.id()));
    }
}
