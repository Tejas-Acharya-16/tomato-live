package com.tomato.common;

import java.time.Duration;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Counts requests in Redis, so all servers share one limit. The window slides: a counter per minute alone
 * would allow the full limit at 11:59:59 and again at 12:00:00, twice as much within two seconds.
 */
@Component
public class RateLimiter {
    // Two counters are enough. 15 s into this minute, 45 s of the last 60 s lie in the minute before, so
    // three quarters of that minute's count are added to this one's. One script, so check and count are one
    // step, and Redis's clock, so that all servers agree on the time.
    private static final DefaultRedisScript<Long> ASK = new DefaultRedisScript<>("""
            local limit, window = tonumber(ARGV[1]), tonumber(ARGV[2])
            local time = redis.call('TIME')
            local now = time[1] * 1000 + math.floor(time[2] / 1000)
            local number = math.floor(now / window)
            local passed = (now % window) / window
            local key = KEYS[1] .. ':' .. number
            local current = tonumber(redis.call('GET', key) or 0)
            local before = tonumber(redis.call('GET', KEYS[1] .. ':' .. (number - 1)) or 0)
            if before * (1 - passed) + current + 1 <= limit then
              redis.call('INCR', key)
              redis.call('PEXPIRE', key, 2 * window)
              return 0
            end
            -- refused requests are not counted; how long until there is room for one?
            if current < limit then
              return math.ceil((1 - (limit - 1 - current) / before - passed) * window)
            end
            return math.ceil((2 - (limit - 1) / current - passed) * window)
            """, Long.class);

    private final StringRedisTemplate redis;

    public RateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Zero if the request may pass, otherwise how long to wait before trying again. */
    public Duration ask(String key, int limit, Duration window) {
        Long wait = redis.execute(ASK, List.of("rate:" + key), String.valueOf(limit), String.valueOf(window.toMillis()));
        return Duration.ofMillis(wait);
    }
}
