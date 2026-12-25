-- Money that has to go back. The row is written in the transaction that cancels a paid order (or that takes money
-- for a cancelled one), so a refund cannot be forgotten. The primary key means one refund per order, ever.
CREATE TABLE refunds (
    order_id     UUID PRIMARY KEY REFERENCES orders(id),
    amount       NUMERIC(10,2) NOT NULL CHECK (amount > 0),
    attempts     INT NOT NULL DEFAULT 0,
    run_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    sent_at      TIMESTAMPTZ,
    provider_ref TEXT
);
CREATE INDEX refunds_to_send ON refunds(run_at) WHERE sent_at IS NULL;

-- Orders that were cancelled before this table existed are owed their money too.
INSERT INTO refunds(order_id, amount) SELECT id, total FROM orders WHERE paid AND status = 'CANCELLED';

-- "My orders", newest first. Customers and restaurants already have an index like this.
CREATE INDEX orders_of_rider ON orders(rider_id, created_at DESC) WHERE rider_id IS NOT NULL;
CREATE INDEX orders_newest   ON orders(created_at DESC);
