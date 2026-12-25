package com.tomato;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tomato.common.RateLimiter;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {"app.dispatch.enabled=false", "app.refunds.enabled=false"})
class RateLimiterTest {
    private static final Duration WINDOW = Duration.ofSeconds(2);

    @Autowired RateLimiter limiter;
    private final String key = UUID.randomUUID().toString();

    /** With a counter per window, 20 would pass at the end of one and 20 more at the start of the next. */
    @Test
    void aNewWindowDoesNotAllowASecondBurst() throws Exception {
        sleepUntil(0.8);
        assertEquals(20, passed(30));
        sleepUntil(0.1);
        int more = passed(30);
        assertTrue(more <= 5, more + " more passed right after the window changed");
    }

    @Test
    void manyAtOnceNeverPassTheLimit() throws Exception {
        sleepUntil(0.1);
        AtomicInteger passed = new AtomicInteger();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 100; i++) pool.submit(() -> passed.addAndGet(passed(1)));
        }
        assertEquals(20, passed.get());
    }

    @Test
    void whoWaitsAsToldMayPass() throws Exception {
        passed(20);
        Duration wait = limiter.ask(key, 20, WINDOW);
        assertFalse(wait.isZero());
        Thread.sleep(wait.toMillis() / 2);
        assertFalse(limiter.ask(key, 20, WINDOW).isZero());
        Thread.sleep(wait.toMillis() / 2 + 20);
        assertTrue(limiter.ask(key, 20, WINDOW).isZero());
    }

    private int passed(int requests) {
        int passed = 0;
        for (int i = 0; i < requests; i++) if (limiter.ask(key, 20, WINDOW).isZero()) passed++;
        return passed;
    }

    /** Waits for the next moment at which this share of a window has passed. */
    private static void sleepUntil(double share) throws InterruptedException {
        long window = WINDOW.toMillis();
        Thread.sleep(Math.floorMod((long) (share * window) - System.currentTimeMillis(), window));
    }
}
