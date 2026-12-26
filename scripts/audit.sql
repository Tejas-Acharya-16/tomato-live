-- Reads the whole history and counts every order that broke a rule. All numbers in "broken" must be 0.
-- It does not trust the code or its counters: who carried what, and when, is worked out again from offers and events.
--   sudo docker compose exec -T postgres psql -U postgres tomato < scripts/audit.sql
WITH steps AS (          -- every change of status, with the one before it
    SELECT order_id, status, lag(status) OVER w AS before
      FROM order_events WINDOW w AS (PARTITION BY order_id ORDER BY id)),
assigned AS (            -- every time a rider got an order, with the offer it came from
    SELECT e.order_id, e.id, e.at, f.rider_id, f.expires_at,
           lead(e.id) OVER (PARTITION BY e.order_id ORDER BY e.id) AS next_assigned
      FROM order_events e
      LEFT JOIN LATERAL (SELECT rider_id, expires_at FROM offers
                          WHERE order_id = e.order_id AND created_at <= e.at
                          ORDER BY created_at DESC LIMIT 1) f ON TRUE
     WHERE e.note = 'rider assigned'),
trips AS (               -- from then until it was delivered, cancelled or taken away from the rider
    SELECT a.*, x.id AS end_id, x.at AS end_at
      FROM assigned a
      LEFT JOIN LATERAL (SELECT id, at FROM order_events
                          WHERE order_id = a.order_id AND id > a.id
                            AND (status IN ('DELIVERED', 'CANCELLED') OR note = 'looking for another rider')
                          ORDER BY id LIMIT 1) x ON TRUE),
carrying AS (            -- how many orders each rider had in hand at every moment
    SELECT rider_id, sum(change) OVER (PARTITION BY rider_id ORDER BY at, change) AS orders
      FROM (SELECT rider_id, at, 1 AS change FROM trips
            UNION ALL SELECT rider_id, end_at, -1 FROM trips WHERE end_at IS NOT NULL) changes),
rules(rule, broken) AS (
    SELECT 'an order had two riders at the same time',
           count(*) FROM trips WHERE next_assigned IS NOT NULL AND (end_id IS NULL OR end_id > next_assigned)
    UNION ALL SELECT 'a rider carried more than their capacity',
           count(DISTINCT rider_id) FROM carrying JOIN riders ON user_id = rider_id WHERE orders > capacity
    UNION ALL SELECT 'an offer was accepted after its 30 s',
           count(*) FROM assigned WHERE at > expires_at + interval '1 second' OR expires_at IS NULL
    UNION ALL SELECT 'an order skipped a step or went backwards',
           count(*) FROM steps WHERE status IS DISTINCT FROM before AND (coalesce(before, 'NEW'), status) NOT IN (
               ('NEW', 'PLACED'), ('PLACED', 'ACCEPTED'), ('ACCEPTED', 'READY'), ('READY', 'PICKED_UP'),
               ('PICKED_UP', 'DELIVERED'), ('PLACED', 'CANCELLED'), ('ACCEPTED', 'CANCELLED'), ('READY', 'CANCELLED'))
    UNION ALL SELECT 'a kitchen started before the money came',
           count(*) FROM order_events a WHERE a.status = 'ACCEPTED' AND NOT EXISTS (
               SELECT FROM order_events p WHERE p.order_id = a.order_id AND p.id < a.id AND p.note = 'payment received')
    UNION ALL SELECT 'an order was paid twice',
           count(*) FROM (SELECT FROM order_events WHERE note = 'payment received' GROUP BY order_id HAVING count(*) > 1) x
    UNION ALL SELECT 'food was delivered by nobody',
           count(*) FROM orders WHERE status IN ('PICKED_UP', 'DELIVERED') AND rider_id IS NULL
    UNION ALL SELECT 'a paid order was cancelled and no refund is written down',
           count(*) FROM orders o WHERE paid AND status = 'CANCELLED' AND NOT EXISTS (SELECT FROM refunds WHERE order_id = o.id)
    UNION ALL SELECT 'a refund without a cancelled order, or sent twice',
           count(*) FROM refunds r JOIN orders o ON o.id = r.order_id
            WHERE o.status <> 'CANCELLED' OR (SELECT count(*) FROM order_events WHERE order_id = o.id AND note = 'refund sent') > 1
    UNION ALL SELECT 'a refund has waited more than an hour',
           count(*) FROM refunds WHERE sent_at IS NULL AND run_at < now() - interval '1 hour'
    UNION ALL SELECT 'ready food was forgotten by dispatch',
           count(*) FROM orders o WHERE status = 'READY' AND rider_id IS NULL
              AND NOT EXISTS (SELECT FROM dispatch_jobs WHERE order_id = o.id)
    UNION ALL SELECT 'the dispatch queue is more than a minute behind',
           count(*) FROM dispatch_jobs WHERE run_at < now() - interval '1 minute'
    UNION ALL SELECT 'a rider''s counter does not match the orders in hand',
           count(*) FROM riders r WHERE active_orders <>
               (SELECT count(*) FROM orders WHERE rider_id = r.user_id AND status IN ('READY', 'PICKED_UP'))
             + (SELECT count(*) FROM freed_slots WHERE rider_id = r.user_id))
SELECT rule, broken FROM rules
UNION ALL SELECT '--- looked at: orders',  count(*) FROM orders
UNION ALL SELECT '--- looked at: offers',  count(*) FROM offers
UNION ALL SELECT '--- looked at: accepts', count(*) FROM assigned;
