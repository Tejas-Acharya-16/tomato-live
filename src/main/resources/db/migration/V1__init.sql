CREATE TABLE users (
    id            UUID PRIMARY KEY,
    role          TEXT NOT NULL CHECK (role IN ('CUSTOMER','RESTAURANT','RIDER','ADMIN')),
    email         TEXT UNIQUE,
    password_hash TEXT,
    name          TEXT NOT NULL,
    lat           DOUBLE PRECISION,
    lng           DOUBLE PRECISION,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- active_orders is the number of accepted, undelivered orders.
-- The CHECK is the last line of defence against over-capacity.
CREATE TABLE riders (
    user_id       UUID PRIMARY KEY REFERENCES users(id),
    capacity      INT NOT NULL CHECK (capacity > 0),
    active_orders INT NOT NULL DEFAULT 0 CHECK (active_orders >= 0 AND active_orders <= capacity)
);

CREATE TABLE orders (
    id              UUID PRIMARY KEY,
    customer_id     UUID NOT NULL REFERENCES users(id),
    restaurant_id   UUID NOT NULL REFERENCES users(id),
    rider_id        UUID REFERENCES riders(user_id),
    status          TEXT NOT NULL CHECK (status IN ('PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED','CANCELLED')),
    paid            BOOLEAN NOT NULL DEFAULT FALSE,
    total           NUMERIC(10,2) NOT NULL CHECK (total > 0),
    items           JSONB NOT NULL,
    drop_lat        DOUBLE PRECISION NOT NULL,
    drop_lng        DOUBLE PRECISION NOT NULL,
    idempotency_key TEXT NOT NULL,
    request_hash    TEXT NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (customer_id, idempotency_key)
);

CREATE TABLE order_events (
    id       BIGSERIAL PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id),
    status   TEXT NOT NULL,
    note     TEXT,
    at       TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX order_events_order ON order_events(order_id, id);

CREATE TABLE offers (
    id         UUID PRIMARY KEY,
    order_id   UUID NOT NULL REFERENCES orders(id),
    rider_id   UUID NOT NULL REFERENCES riders(user_id),
    status     TEXT NOT NULL CHECK (status IN ('PENDING','ACCEPTED','EXPIRED','CANCELLED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    expires_at TIMESTAMPTZ NOT NULL
);
-- At most one live offer, and at most one accepted offer, per order.
CREATE UNIQUE INDEX one_pending_offer_per_order  ON offers(order_id) WHERE status = 'PENDING';
CREATE UNIQUE INDEX one_accepted_offer_per_order ON offers(order_id) WHERE status = 'ACCEPTED';
CREATE INDEX offers_rider_pending ON offers(rider_id) WHERE status = 'PENDING';

-- The dispatch queue. A row is written in the same transaction that marks the order READY,
-- so a job can never be lost between the database and a separate broker.
CREATE TABLE dispatch_jobs (
    order_id UUID PRIMARY KEY REFERENCES orders(id),
    run_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    attempts INT NOT NULL DEFAULT 0
);
CREATE INDEX dispatch_jobs_due ON dispatch_jobs(run_at);

-- Primary key on the provider's event id makes webhook replays harmless.
CREATE TABLE payment_events (
    id          TEXT PRIMARY KEY,
    order_id    UUID NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
