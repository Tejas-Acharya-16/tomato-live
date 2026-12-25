package com.tomato.tracking;

import com.tomato.common.Point;
import com.tomato.order.OrderChanged;
import com.tomato.rider.LocationStore;
import jakarta.annotation.PreDestroy;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Tells every server what changed, through Redis pub/sub. Each server holds the streams of its own
 * customers only, and the change may have been made on another one. Messages carry ids, not states:
 * the receiver reads the order itself, so a late message can never show an old status.
 */
@Component
public class TrackingMessages {
    private static final String ORDER_CHANGED = "order-changed";

    private static final Logger log = LoggerFactory.getLogger(TrackingMessages.class);

    private final TrackingHub hub;
    private final StringRedisTemplate redis;
    private final RedisMessageListenerContainer listener = new RedisMessageListenerContainer();

    public TrackingMessages(TrackingHub hub, StringRedisTemplate redis, RedisConnectionFactory connections) {
        this.hub = hub;
        this.redis = redis;
        listener.setConnectionFactory(connections);
        // One thread keeps the positions of a rider in order. It only looks things up; the hub pushes on threads of its own.
        listener.setTaskExecutor(Executors.newSingleThreadExecutor(Thread.ofVirtual().factory()));
        listener.addMessageListener((message, pattern) -> {
            String[] part = message.toString().split(" "); // order, and its rider if there is one
            hub.orderChanged(UUID.fromString(part[0]), part.length > 1 ? UUID.fromString(part[1]) : null);
        }, ChannelTopic.of(ORDER_CHANGED));
        listener.addMessageListener((message, pattern) -> {
            String[] part = message.toString().split(" "); // rider, lat, lng
            hub.riderMoved(UUID.fromString(part[0]), new Point(Double.valueOf(part[1]), Double.valueOf(part[2])));
        }, ChannelTopic.of(LocationStore.MOVED));
        listener.afterPropertiesSet();
    }

    /** Subscribes as soon as Redis answers, so the server starts without it. Later interruptions the Redis client repairs. */
    @Scheduled(fixedDelay = 2_000)
    void listen() {
        if (listener.isRunning()) return;
        try {
            listener.start();
        } catch (RuntimeException e) {
            listener.stop();
            log.warn("Not listening for other servers yet: {}", e.getMessage());
        }
    }

    @PreDestroy
    void stop() throws Exception {
        listener.destroy();
    }

    /** Runs only after the change is committed, and not on the request's thread: Redis may be slow or down. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void announce(OrderChanged change) {
        Thread.startVirtualThread(() -> {
            try {
                String rider = change.riderId() == null ? "" : " " + change.riderId();
                redis.convertAndSend(ORDER_CHANGED, change.orderId() + rider);
            } catch (DataAccessException e) {
                hub.orderChanged(change.orderId(), change.riderId()); // no Redis: at least the customers on this server hear it
            }
        });
    }
}
