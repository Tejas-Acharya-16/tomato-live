package com.tomato.tracking;

import com.tomato.common.ApiException;
import com.tomato.common.Point;
import com.tomato.order.Order;
import com.tomato.order.OrderRepository;
import com.tomato.rider.LocationStore;
import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Keeps the open SSE connections of this server and pushes to them.
 *
 * <p>Every push runs on its own virtual thread and holds the lock of its order. It reads the state
 * after taking the lock, so whichever push goes last sends the newest state, and a client that
 * reads slowly delays nobody except others watching the same order.
 */
@Component
public class TrackingHub {
    private static final Logger log = LoggerFactory.getLogger(TrackingHub.class);

    /** The open connections for one order, and the last state read from the database. */
    private static final class Channel {
        final Set<SseEmitter> emitters = ConcurrentHashMap.newKeySet();
        final ReentrantLock sending = new ReentrantLock();
        final AtomicReference<Point> unsentPosition = new AtomicReference<>();
        volatile Order order;
        volatile Eta.Basis basis;

        boolean isWaitingFor(UUID riderId) {
            Order o = order;
            return o != null && riderId.equals(o.riderId()) && !o.status().isFinal();
        }

        boolean missed(Order now) {
            Order o = order;
            return o == null || o.status() != now.status() || !Objects.equals(o.riderId(), now.riderId());
        }
    }

    // A comment: SSE clients skip it, so nobody has to handle a message that is not JSON.
    private static final Set<ResponseBodyEmitter.DataWithMediaType> KEEP_ALIVE = SseEmitter.event().comment("keep-alive").build();

    private final Map<UUID, Channel> channels = new ConcurrentHashMap<>();
    // Rider -> watched orders, so a ping looks up its own orders instead of scanning every open stream.
    private final Map<UUID, Set<UUID>> watchedByRider = new ConcurrentHashMap<>();
    private final AtomicInteger viewers = new AtomicInteger();
    private final OrderRepository orders;
    private final LocationStore locations;
    private final EtaService etas;
    private final int maxViewers;

    public TrackingHub(OrderRepository orders, LocationStore locations, EtaService etas,
                       @Value("${app.tracking.max-viewers}") int maxViewers) {
        this.orders = orders;
        this.locations = locations;
        this.etas = etas;
        this.maxViewers = maxViewers;
    }

    /**
     * An open stream costs about 115 KB here and 180 KB in the load balancer. One too many is refused,
     * so that watching never takes ordering down with it.
     */
    public SseEmitter subscribe(UUID orderId) {
        if (viewers.incrementAndGet() > maxViewers) {
            viewers.decrementAndGet();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "TOO_MANY_VIEWERS",
                    "Live tracking is full right now. Ask GET /api/orders/{id} every few seconds instead");
        }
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
        push(orderId, channel -> sendStatus(orderId, channel, Set.of(emitter)));
        return emitter;
    }

    /** The other orders of the same rider get a new ETA too: a stop was added to their way, or is done. */
    public void orderChanged(UUID orderId, UUID riderId) {
        push(orderId, channel -> sendStatus(orderId, channel, channel.emitters));
        if (riderId == null) return;
        for (UUID other : watchedByRider.getOrDefault(riderId, Set.of())) {
            if (!other.equals(orderId)) push(other, channel -> sendStatus(other, channel, channel.emitters));
        }
    }

    public void riderMoved(UUID riderId, Point at) {
        for (UUID orderId : watchedByRider.getOrDefault(riderId, Set.of())) {
            Channel channel = channels.get(orderId);
            if (channel == null || !channel.isWaitingFor(riderId)) {
                forget(riderId, orderId);
            } else if (channel.unsentPosition.getAndSet(at) == null) {
                // If a push is already waiting for its turn, it will pick up this newer position.
                push(orderId, c -> {
                    Point newest = c.unsentPosition.getAndSet(null);
                    if (newest != null) sendAll(orderId, c.emitters, message(snapshot("location", c, newest)));
                });
            }
        }
    }

    private interface Push {
        void to(Channel channel);
    }

    private void push(UUID orderId, Push work) {
        Channel channel = channels.get(orderId);
        if (channel == null) return; // nobody is watching this order
        Thread.startVirtualThread(() -> {
            channel.sending.lock();
            try {
                work.to(channel);
            } catch (RuntimeException e) {
                log.warn("Could not push order {}: {}", orderId, e.getMessage());
            } finally {
                channel.sending.unlock();
            }
        });
    }

    private void sendStatus(UUID orderId, Channel channel, Set<SseEmitter> to) {
        Order order = orders.get(orderId);
        channel.order = order;
        channel.basis = etas.basisOf(order);
        if (order.riderId() != null) {
            watchedByRider.compute(order.riderId(), (id, watched) -> {
                Set<UUID> set = watched == null ? ConcurrentHashMap.newKeySet() : watched;
                set.add(orderId);
                return set;
            });
        }
        sendAll(orderId, to, message(snapshot("status", channel, null)));
        if (order.status().isFinal()) to.forEach(SseEmitter::complete); // nothing more will ever change
    }

    private Map<String, Object> snapshot(String type, Channel channel, Point at) {
        Order order = channel.order;
        Point rider = at != null || order.riderId() == null || order.status().isFinal()
                ? at : locations.positionOf(order.riderId());
        Map<String, Object> data = new HashMap<>();
        data.put("type", type);
        data.put("order_id", order.id());
        data.put("status", order.status());
        data.put("rider_id", order.riderId());
        data.put("rider_location", rider);
        data.put("eta_seconds", Eta.seconds(order, rider, channel.basis, Instant.now()));
        return data;
    }

    /** No event name, so every client gets it, including a browser's plain onmessage. The type is in the data. */
    private static Set<ResponseBodyEmitter.DataWithMediaType> message(Map<String, Object> data) {
        return SseEmitter.event().data(data).build();
    }

    private void sendAll(UUID orderId, Set<SseEmitter> emitters, Set<ResponseBodyEmitter.DataWithMediaType> message) {
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(message);
            } catch (IOException | IllegalStateException e) {
                remove(orderId, emitter); // client went away
            }
        }
    }

    private void remove(UUID orderId, SseEmitter emitter) {
        channels.computeIfPresent(orderId, (id, channel) -> {
            if (channel.emitters.remove(emitter)) viewers.decrementAndGet();
            return channel.emitters.isEmpty() ? null : channel;
        });
    }

    /** Checks again inside compute(), in case somebody has started watching the order in the meantime. */
    private void forget(UUID riderId, UUID orderId) {
        watchedByRider.computeIfPresent(riderId, (id, watched) -> {
            Channel channel = channels.get(orderId);
            if (channel == null || !channel.isWaitingFor(riderId)) watched.remove(orderId);
            return watched.isEmpty() ? null : watched;
        });
    }

    /** Keeps proxies from closing a quiet connection, and drops riders nobody is watching any more. */
    @Scheduled(fixedDelay = 15_000)
    void heartbeat() {
        channels.keySet().forEach(orderId ->
                push(orderId, channel -> sendAll(orderId, channel.emitters, KEEP_ALIVE)));
        watchedByRider.forEach((riderId, watched) -> new HashSet<>(watched).forEach(orderId -> {
            if (!channels.containsKey(orderId)) forget(riderId, orderId);
        }));
    }

    /** A message can get lost while a server reconnects to Redis. One query finds every order that moved on without us. */
    @Scheduled(fixedDelay = 5_000)
    void catchUp() {
        for (Order now : orders.all(channels.keySet())) {
            Channel channel = channels.get(now.id());
            if (channel != null && channel.missed(now)) orderChanged(now.id(), now.riderId());
        }
    }

    /** Without this a restart waits 30 s for streams that never end. Browsers reconnect by themselves. */
    @EventListener(ContextClosedEvent.class)
    void closeAll() {
        channels.values().forEach(channel -> channel.emitters.forEach(SseEmitter::complete));
    }
}
