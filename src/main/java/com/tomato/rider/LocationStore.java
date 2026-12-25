package com.tomato.rider;

import com.tomato.common.Point;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.Metrics;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Rider positions live only in Redis: a GEO set for "who is near", and a sorted set of
 * last-ping times for "who is still online". Pings never touch Postgres.
 */
@Component
public class LocationStore {
    private static final String GEO = "riders:geo";
    private static final String SEEN = "riders:seen";

    // Runs atomically inside Redis, so a ping cannot slip in between the read and the delete.
    private static final DefaultRedisScript<Long> SWEEP = new DefaultRedisScript<>("""
            local stale = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', ARGV[1], 'LIMIT', 0, 1000)
            for _, id in ipairs(stale) do
              redis.call('ZREM', KEYS[1], id)
              redis.call('ZREM', KEYS[2], id)
            end
            return #stale
            """, Long.class);

    private final StringRedisTemplate redis;
    private final long offlineAfterMs;

    public LocationStore(StringRedisTemplate redis, @Value("${app.rider.offline-after-seconds}") long offlineAfter) {
        this.redis = redis;
        this.offlineAfterMs = offlineAfter * 1000;
    }

    public void ping(UUID riderId, Point at) {
        String id = riderId.toString();
        redis.opsForGeo().add(GEO, new org.springframework.data.geo.Point(at.lng(), at.lat()), id);
        redis.opsForZSet().add(SEEN, id, System.currentTimeMillis());
    }

    /** Online riders within the radius, nearest first. */
    public List<UUID> nearest(Point from, double radiusKm, int limit) {
        var results = redis.opsForGeo().search(GEO,
                GeoReference.fromCoordinate(from.lng(), from.lat()),
                new Distance(radiusKm, Metrics.KILOMETERS),
                RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs().sortAscending().limit(limit));
        List<UUID> riders = new ArrayList<>();
        if (results == null) return riders;
        List<String> ids = new ArrayList<>();
        for (var result : results) ids.add(result.getContent().getName());
        if (ids.isEmpty()) return riders;
        // ZMSCORE: all last-ping times in one round trip instead of one per rider.
        List<Double> seen = redis.opsForZSet().score(SEEN, ids.toArray());
        long cutoff = System.currentTimeMillis() - offlineAfterMs;
        for (int i = 0; i < ids.size(); i++) {
            Double at = seen.get(i);
            if (at != null && at >= cutoff) riders.add(UUID.fromString(ids.get(i)));
        }
        return riders;
    }

    public long onlineCount() {
        Long count = redis.opsForZSet().count(SEEN, System.currentTimeMillis() - offlineAfterMs, Double.MAX_VALUE);
        return count == null ? 0 : count;
    }

    /** Last known position, or null if the rider is offline. */
    public Point positionOf(UUID riderId) {
        var found = redis.opsForGeo().position(GEO, riderId.toString());
        if (found == null || found.isEmpty() || found.get(0) == null) return null;
        return new Point(found.get(0).getY(), found.get(0).getX());
    }

    @Scheduled(fixedDelay = 10_000)
    void removeSilentRiders() {
        String cutoff = Long.toString(System.currentTimeMillis() - offlineAfterMs);
        redis.execute(SWEEP, List.of(GEO, SEEN), cutoff);
    }
}
