package com.tomato.dispatch;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Background consumers of the dispatch queue. No HTTP request ever runs dispatch. */
@Component
public class DispatchWorker {
    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);
    private final DispatchService service;
    private final boolean enabled;
    private final int workers;
    private ExecutorService pool;
    private volatile boolean running = true;

    public DispatchWorker(DispatchService service, @Value("${app.dispatch.enabled}") boolean enabled,
                          @Value("${app.dispatch.workers}") int workers) {
        this.service = service;
        this.enabled = enabled;
        this.workers = workers;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!enabled) return;
        pool = Executors.newFixedThreadPool(workers);
        for (int i = 0; i < workers; i++) pool.submit(this::loop);
    }

    private void loop() {
        while (running) {
            try {
                if (!service.runOne()) Thread.sleep(300); // queue is empty
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                // The transaction rolled back, so the work is still queued and will be retried.
                log.warn("Dispatch attempt failed", e);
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

    @PreDestroy
    void stop() {
        running = false;
        if (pool != null) pool.shutdownNow();
    }
}
