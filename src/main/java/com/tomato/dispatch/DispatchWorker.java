package com.tomato.dispatch;

import com.tomato.common.QueueWorker;
import com.tomato.order.OrderChanged;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** Background consumers of the dispatch queue. No HTTP request ever runs dispatch. */
@Component
public class DispatchWorker {
    // For work that another server queued, and for offers that ran out. Work queued here wakes a thread at once.
    private static final long LOOK_AGAIN_MS = 300;

    private final DispatchService service;
    private final boolean enabled;
    private final int threads;
    private volatile QueueWorker worker;

    public DispatchWorker(DispatchService service, @Value("${app.dispatch.enabled}") boolean enabled,
                          @Value("${app.dispatch.workers}") int threads) {
        this.service = service;
        this.enabled = enabled;
        this.threads = threads;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (enabled) worker = new QueueWorker("dispatch", threads, LOOK_AGAIN_MS, service::runOne);
    }

    /** An order became ready or a rider became free. The commit comes first, so the worker is sure to see it. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void orderChanged(OrderChanged change) {
        if (worker != null) worker.wakeUp();
    }

    @PreDestroy
    void stop() {
        if (worker != null) worker.stop();
    }
}
