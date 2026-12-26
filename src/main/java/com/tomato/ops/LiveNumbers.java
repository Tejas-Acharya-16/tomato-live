package com.tomato.ops;

import com.tomato.dispatch.SurgeQueue;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** How dispatch is doing at this moment, read from the same tables that the workers use. */
@Component
public class LiveNumbers {
    @Schema(name = "LiveNumbers")
    public record Now(
            long ridersOnline,
            @Schema(description = "Ready, and every rider asked so far has let the offer pass, or none was in reach") long ordersWaiting,
            boolean surge,
            @Schema(description = "How long the oldest due job has been lying in the queue. Above a few seconds the workers are stuck: wake somebody up") double queueBehindSeconds,
            long refundsToSend,
            @Schema(description = "Orders of the last hour that were offered to a rider") long offeredLastHour,
            @Schema(nullable = true, description = "Food ready to first offer: half were faster than this") Double offerP50Seconds,
            @Schema(nullable = true, description = "95 of 100 were faster than this") Double offerP95Seconds) {}

    private record Offers(long orders, Double p50, Double p95) {}

    private final JdbcClient db;
    private final SurgeQueue queue;

    public LiveNumbers(JdbcClient db, SurgeQueue queue) {
        this.db = db;
        this.queue = queue;
    }

    public Now read() {
        SurgeQueue.State state = queue.state();
        double behind = db.sql("""
                        SELECT coalesce(extract(epoch FROM clock_timestamp() - min(run_at)), 0) FROM dispatch_jobs
                         WHERE run_at <= clock_timestamp()
                        """).query(Double.class).single();
        long refunds = db.sql("SELECT count(*) FROM refunds WHERE sent_at IS NULL").query(Long.class).single();
        Offers offers = db.sql("""
                        SELECT count(*) AS orders,
                               percentile_cont(0.5)  WITHIN GROUP (ORDER BY waited) AS p50,
                               percentile_cont(0.95) WITHIN GROUP (ORDER BY waited) AS p95
                          FROM (SELECT extract(epoch FROM
                                         (SELECT min(f.created_at) FROM offers f WHERE f.order_id = o.id)
                                       - (SELECT min(e.at) FROM order_events e WHERE e.order_id = o.id AND e.status = 'READY'))
                                       AS waited
                                  FROM orders o WHERE o.created_at > now() - interval '1 hour') t
                         WHERE waited IS NOT NULL
                        """).query(Offers.class).single();
        return new Now(state.onlineRiders(), state.waitingOrders(), state.surge(), rounded(behind), refunds,
                offers.orders(), rounded(offers.p50()), rounded(offers.p95()));
    }

    private static Double rounded(Double seconds) {
        return seconds == null ? null : Math.round(seconds * 1000) / 1000.0;
    }
}
