package com.tomato.payment;

import com.tomato.common.QueueWorker;
import com.tomato.order.OrderChanged;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** One thread of its own: a slow payment provider must not hold up dispatch. */
@Component
public class RefundWorker {
    private final RefundService refunds;
    private final boolean enabled;
    private volatile QueueWorker worker;

    public RefundWorker(RefundService refunds, @Value("${app.refunds.enabled}") boolean enabled) {
        this.refunds = refunds;
        this.enabled = enabled;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (enabled) worker = new QueueWorker("refunds", 1, 2_000, refunds::sendOne);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void orderChanged(OrderChanged change) {
        if (worker != null) worker.wakeUp();
    }

    @PreDestroy
    void stop() {
        if (worker != null) worker.stop();
    }
}
