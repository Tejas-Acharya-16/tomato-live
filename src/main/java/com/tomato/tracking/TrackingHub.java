package com.tomato.tracking;

import com.tomato.common.Point;
import com.tomato.order.Order;
import com.tomato.order.OrderChanged;
import com.tomato.order.OrderRepository;
import com.tomato.rider.LocationStore;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Keeps the open SSE connections of this server and pushes to them. */
@Component
public class TrackingHub {
    private final Map<UUID, Set<SseEmitter>> subscribers = new ConcurrentHashMap<>();
    private final Map<UUID, Order> watched = new ConcurrentHashMap<>();
    // Slow clients must not slow down rider pings, so sends happen on their own threads.
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private final OrderRepository orders;
    private final LocationStore locations;

    public TrackingHub(OrderRepository orders, LocationStore locations) {
        this.orders = orders;
        this.locations = locations;
    }

    public SseEmitter subscribe(UUID orderId) {
        SseEmitter emitter = new SseEmitter(30 * 60_000L);
        subscribers.computeIfAbsent(orderId, id -> ConcurrentHashMap.newKeySet()).add(emitter);
        Runnable leave = () -> remove(orderId, emitter);
        emitter.onCompletion(leave);
        emitter.onTimeout(leave);
        emitter.onError(e -> leave.run());

        // Send the current state straight away, so a late or reconnecting client is up to date.
        Order order = orders.get(orderId);
        watched.put(orderId, order);
        send(orderId, emitter, "status", snapshot(order, null));
        return emitter;
    }

    public void riderMoved(UUID riderId, Point at) {
        for (Order order : watched.values()) {
            if (riderId.equals(order.riderId()) && !order.status().isFinal()) {
                broadcast(order.id(), "location", snapshot(order, at));
            }
        }
    }

    /** Runs only after the change is committed, so clients never see a state that rolled back. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void orderChanged(OrderChanged change) {
        if (!subscribers.containsKey(change.orderId())) return;
        sender.execute(() -> {
            Order order = orders.get(change.orderId());
            watched.put(order.id(), order);
            Map<String, Object> data = snapshot(order, null);
            for (SseEmitter emitter : subscribers.getOrDefault(order.id(), Set.of())) {
                deliver(order.id(), emitter, "status", data);
                if (order.status().isFinal()) emitter.complete();
            }
        });
    }

    private Map<String, Object> snapshot(Order order, Point at) {
        Point rider = at != null || order.riderId() == null || order.status().isFinal()
                ? at : locations.positionOf(order.riderId());
        Map<String, Object> data = new HashMap<>();
        data.put("order_id", order.id());
        data.put("status", order.status());
        data.put("rider_id", order.riderId());
        data.put("rider_location", rider);
        data.put("eta_seconds", Eta.seconds(order, rider));
        return data;
    }

    private void broadcast(UUID orderId, String event, Map<String, Object> data) {
        for (SseEmitter emitter : subscribers.getOrDefault(orderId, Set.of())) {
            send(orderId, emitter, event, data);
        }
    }

    private void send(UUID orderId, SseEmitter emitter, String event, Object data) {
        sender.execute(() -> deliver(orderId, emitter, event, data));
    }

    private void deliver(UUID orderId, SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data));
        } catch (IOException | IllegalStateException e) {
            remove(orderId, emitter); // client went away
        }
    }

    private void remove(UUID orderId, SseEmitter emitter) {
        Set<SseEmitter> set = subscribers.get(orderId);
        if (set == null) return;
        set.remove(emitter);
        if (set.isEmpty()) {
            subscribers.remove(orderId);
            watched.remove(orderId);
        }
    }

    @Scheduled(fixedDelay = 15_000)
    void heartbeat() {
        subscribers.forEach((orderId, set) -> set.forEach(e -> send(orderId, e, "ping", "keep-alive")));
    }
}
