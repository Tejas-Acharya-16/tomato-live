package com.tomato.tracking;

import com.tomato.common.Point;
import com.tomato.order.Order;
import com.tomato.order.OrderChanged;
import com.tomato.order.OrderRepository;
import com.tomato.rider.LocationStore;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Keeps the open SSE connections of this server and pushes to them.
 *
 * <p>All reading and sending for one order happens on one "lane" (a single thread chosen by the
 * order id). So messages for an order leave in the order the state was read, and a slow client
 * delays only the orders that share its lane.
 */
@Component
public class TrackingHub {
    private static final int LANES = 4;

    /** The open connections for one order, and the last state read from the database. */
    private static final class Channel {
        final Set<SseEmitter> emitters = ConcurrentHashMap.newKeySet();
        volatile Order order;
    }

    private final Map<UUID, Channel> channels = new ConcurrentHashMap<>();
    private final ExecutorService[] lanes = IntStream.range(0, LANES)
            .mapToObj(i -> Executors.newSingleThreadExecutor())
            .toArray(ExecutorService[]::new);
    private final OrderRepository orders;
    private final LocationStore locations;

    public TrackingHub(OrderRepository orders, LocationStore locations) {
        this.orders = orders;
        this.locations = locations;
    }

    public SseEmitter subscribe(UUID orderId) {
        SseEmitter emitter = new SseEmitter(30 * 60_000L);
        // compute() makes "create the channel and join it" one step, so a leaving client cannot drop it.
        channels.compute(orderId, (id, channel) -> {
            Channel c = channel == null ? new Channel() : channel;
            c.emitters.add(emitter);
            return c;
        });
        Runnable leave = () -> remove(orderId, emitter);
        emitter.onCompletion(leave);
        emitter.onTimeout(leave);
        emitter.onError(e -> leave.run());

        // Send the current state straight away, so a late or reconnecting client is up to date.
        onLane(orderId, () -> publish(orderId, emitter));
        return emitter;
    }

    /** Runs only after the change is committed, so clients never see a state that rolled back. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void orderChanged(OrderChanged change) {
        if (!channels.containsKey(change.orderId())) return;
        onLane(change.orderId(), () -> publish(change.orderId(), null));
    }

    public void riderMoved(UUID riderId, Point at) {
        channels.forEach((orderId, channel) -> {
            Order order = channel.order;
            if (order != null && riderId.equals(order.riderId()) && !order.status().isFinal()) {
                onLane(orderId, () -> channel.emitters.forEach(
                        e -> deliver(orderId, e, "location", snapshot(channel.order, at))));
            }
        });
    }

    /** Reads the order and sends it to one new client, or to everyone watching it. */
    private void publish(UUID orderId, SseEmitter only) {
        Channel channel = channels.get(orderId);
        if (channel == null) return;
        Order order = orders.get(orderId);
        channel.order = order;
        Map<String, Object> data = snapshot(order, null);
        for (SseEmitter emitter : only == null ? channel.emitters : Set.of(only)) {
            deliver(orderId, emitter, "status", data);
            if (order.status().isFinal()) emitter.complete(); // nothing more will ever change
        }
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

    private void onLane(UUID orderId, Runnable task) {
        lanes[Math.floorMod(orderId.hashCode(), LANES)].execute(task);
    }

    private void deliver(UUID orderId, SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data));
        } catch (IOException | IllegalStateException e) {
            remove(orderId, emitter); // client went away
        }
    }

    private void remove(UUID orderId, SseEmitter emitter) {
        channels.computeIfPresent(orderId, (id, channel) -> {
            channel.emitters.remove(emitter);
            return channel.emitters.isEmpty() ? null : channel;
        });
    }

    /** Keeps proxies from closing a quiet connection. */
    @Scheduled(fixedDelay = 15_000)
    void heartbeat() {
        channels.forEach((orderId, channel) -> onLane(orderId,
                () -> channel.emitters.forEach(e -> deliver(orderId, e, "ping", "keep-alive"))));
    }

    @PreDestroy
    void stop() {
        for (ExecutorService lane : lanes) lane.shutdownNow();
    }
}
