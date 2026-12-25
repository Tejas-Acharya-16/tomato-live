package com.tomato.tracking;

import com.tomato.common.Point;
import com.tomato.order.Order;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;

/** Looks up what {@link Eta} needs to know. */
@Service
public class EtaService {
    private final OrderRepository orders;

    public EtaService(OrderRepository orders) {
        this.orders = orders;
    }

    public Long seconds(Order order, Point rider) {
        return Eta.seconds(order, rider, basisOf(order), Instant.now());
    }

    /** Changes only when an order changes, so tracking keeps it and a rider's ping needs no SQL. */
    Eta.Basis basisOf(Order order) {
        boolean cooking = order.status() == OrderStatus.PLACED || order.status() == OrderStatus.ACCEPTED;
        boolean onTheRoad = order.riderId() != null && !order.status().isFinal();
        return new Eta.Basis(
                onTheRoad ? orders.carriedBy(order.riderId()) : List.of(),
                cooking ? orders.usualCookingSeconds(order.restaurantId()).orElse(Eta.USUAL_COOKING) : 0);
    }
}
