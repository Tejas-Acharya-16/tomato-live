package com.tomato.common;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Threads that empty a queue table. The work does one piece and returns false when there is none. Then a
 * thread waits until {@link #wakeUp} is called, or looks again after a while by itself.
 */
public class QueueWorker {
    private static final Logger log = LoggerFactory.getLogger(QueueWorker.class);
    private final String name;
    private final int threads;
    private final long lookAgainMs;
    private final BooleanSupplier work;
    private final Semaphore wakeUp = new Semaphore(0);
    private final ExecutorService pool;
    private volatile boolean running = true;

    public QueueWorker(String name, int threads, long lookAgainMs, BooleanSupplier work) {
        this.name = name;
        this.threads = threads;
        this.lookAgainMs = lookAgainMs;
        this.work = work;
        this.pool = Executors.newFixedThreadPool(threads, Thread.ofPlatform().name(name + "-", 1).factory());
        for (int i = 0; i < threads; i++) pool.submit(this::loop);
    }

    public void wakeUp() {
        if (wakeUp.availablePermits() < threads) wakeUp.release();
    }

    private void loop() {
        while (running) {
            try {
                if (!work.getAsBoolean()) wakeUp.tryAcquire(lookAgainMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                // The transaction rolled back, so the work is still queued and will be tried again.
                log.warn("{}: one piece of work failed", name, e);
                pause();
            }
        }
    }

    private void pause() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
        }
    }

    public void stop() {
        running = false;
        pool.shutdownNow();
    }
}
