-- The queue is served oldest first, so a new order cannot keep jumping ahead of one that is waiting.
ALTER TABLE dispatch_jobs ADD COLUMN enqueued_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp();

-- Found by watching rows read per second while orders waited for riders.
CREATE INDEX offers_by_order     ON offers(order_id, created_at);
CREATE INDEX orders_to_batch     ON orders(restaurant_id) WHERE status = 'READY' AND rider_id IS NOT NULL;
CREATE INDEX orders_latest       ON orders(customer_id, created_at DESC);
CREATE INDEX orders_still_open   ON orders(created_at) WHERE status NOT IN ('DELIVERED','CANCELLED');
