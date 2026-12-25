package com.tomato.dispatch;

import com.tomato.order.OrderChanged;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** Background consumers of the dispatch queue. No HTTP request ever runs dispatch. */
@Component
public class DispatchWorker {
    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);
    private final DispatchService service;
    private final boolean enabled;
    private final int workers;
    private final Semaphore wakeUp = new Semaphore(0);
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

    /** An order became ready or a rider became free. The commit comes first, so the worker is sure to see it. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void orderChanged(OrderChanged change) {
        if (wakeUp.availablePermits() < workers) wakeUp.release();
    }

    private void loop() {
        while (running) {
            try {
                // Queue empty: wait for a change on this server, or look again after 300 ms for work that
                // another server queued and for offers that ran out.
                if (!service.runOne()) wakeUp.tryAcquire(300, TimeUnit.MILLISECONDS);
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
