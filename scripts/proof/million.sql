-- One million finished orders with everything that belongs to them: 6.9 million status changes, 950,000 offers,
-- 50,000 refunds. Every rider has one order at a time, so scripts/audit.sql must still find nothing wrong.
-- The demo restaurant gets 10,000 of them, the demo customer 1,000 and the demo rider 100.
SET synchronous_commit = off;
INSERT INTO users(id, role, name, lat, lng) SELECT gen_random_uuid(), 'CUSTOMER', 'old customer', 9 + random() * 20, 70 + random() * 16 FROM generate_series(1, 200000);
INSERT INTO users(id, role, name, lat, lng) SELECT gen_random_uuid(), 'RESTAURANT', 'old restaurant', 9 + random() * 20, 70 + random() * 16 FROM generate_series(1, 2000);
INSERT INTO users(id, role, name) SELECT gen_random_uuid(), 'RIDER', 'old rider' FROM generate_series(1, 9999);
INSERT INTO riders(user_id, capacity) SELECT id, 2 FROM users WHERE name = 'old rider';

CREATE TEMP TABLE c AS SELECT id, row_number() OVER () n FROM users WHERE name = 'old customer';
CREATE TEMP TABLE r AS SELECT id, row_number() OVER () n FROM users WHERE name = 'old restaurant';
CREATE TEMP TABLE d AS SELECT id, row_number() OVER () - 1 n FROM (SELECT id FROM users WHERE email = 'rider@demo.tomato' UNION ALL SELECT id FROM users WHERE name = 'old rider') x;
CREATE TEMP TABLE o AS
    SELECT gen_random_uuid() id, i, random() < .05 AS cancelled,
           CASE WHEN i % 1000 = 1 THEN (SELECT id FROM users WHERE email = 'customer@demo.tomato') ELSE c.id END AS customer,
           CASE WHEN i % 100 = 1 THEN (SELECT id FROM users WHERE email = 'restaurant@demo.tomato') ELSE r.id END AS restaurant,
           d.id AS rider,
           now() - interval '3 hours' - (i / 10000) * interval '4 hours' - (i % 10000) * interval '1 second' AS placed
    FROM generate_series(1, 1000000) i JOIN c ON c.n = 1 + i % 200000 JOIN r ON r.n = 1 + i % 1999 JOIN d ON d.n = i % 10000;

INSERT INTO orders(id, customer_id, restaurant_id, rider_id, status, paid, total, items, drop_lat, drop_lng, idempotency_key, request_hash, created_at, updated_at)
    SELECT id, customer, restaurant, CASE WHEN cancelled THEN NULL ELSE rider END, CASE WHEN cancelled THEN 'CANCELLED' ELSE 'DELIVERED' END,
           true, 220, '[{"name":"biryani","qty":1}]', 20, 78, id::text, 'old', placed, placed + interval '40 minutes' FROM o ORDER BY placed;
INSERT INTO order_events(order_id, status, note, at)
    SELECT id, status, note, placed + minute * interval '1 minute'
    FROM o CROSS JOIN (VALUES (1, 'PLACED', NULL, 0), (2, 'PLACED', 'payment received', 1), (3, 'ACCEPTED', NULL, 2), (4, 'READY', NULL, 20),
                              (5, 'READY', 'rider assigned', 21), (6, 'PICKED_UP', NULL, 25), (7, 'DELIVERED', NULL, 40)) s(step, status, note, minute)
    WHERE NOT cancelled ORDER BY placed, step;
INSERT INTO order_events(order_id, status, note, at)
    SELECT id, status, note, placed + minute * interval '1 minute'
    FROM o CROSS JOIN (VALUES (1, 'PLACED', NULL, 0), (2, 'PLACED', 'payment received', 1), (3, 'CANCELLED', NULL, 3), (4, 'CANCELLED', 'refund sent', 4)) s(step, status, note, minute)
    WHERE cancelled ORDER BY placed, step;
INSERT INTO offers(id, order_id, rider_id, status, created_at, expires_at)
    SELECT gen_random_uuid(), id, rider, 'ACCEPTED', placed + interval '20 min 50 s', placed + interval '21 min 20 s' FROM o WHERE NOT cancelled;
INSERT INTO refunds(order_id, amount, attempts, sent_at) SELECT id, 220, 1, placed + interval '4 min' FROM o WHERE cancelled;
INSERT INTO payment_events(id, order_id) SELECT 'evt_' || id, id FROM o;
ANALYZE;
