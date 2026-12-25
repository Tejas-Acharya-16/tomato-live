-- Where the time between "food is ready" and "a rider accepted" goes, per minute, in seconds.
-- "offer" is the server's part (queue, search, insert). "accept" is the rider's part (their polling and network).
--   sudo docker compose exec -T postgres psql -U postgres tomato < scripts/latency.sql
WITH ready AS (SELECT order_id, min(at) AS at FROM order_events WHERE status = 'READY' AND note IS NULL GROUP BY order_id),
     offered AS (SELECT order_id, min(created_at) AS at FROM offers GROUP BY order_id),
     accepted AS (SELECT order_id, min(at) AS at FROM order_events WHERE note = 'rider assigned' GROUP BY order_id),
     steps AS (SELECT date_trunc('minute', ready.at) AS minute,
                      extract(epoch FROM offered.at - ready.at) AS offer,
                      extract(epoch FROM accepted.at - offered.at) AS accept
                 FROM ready JOIN offered USING (order_id) JOIN accepted USING (order_id)
                WHERE ready.at > now() - interval '1 hour')
SELECT to_char(minute, 'HH24:MI') AS minute, count(*) AS orders,
       round(percentile_cont(0.5)  WITHIN GROUP (ORDER BY offer)::numeric, 2)  AS offer_p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY offer)::numeric, 2)  AS offer_p95,
       round(percentile_cont(0.5)  WITHIN GROUP (ORDER BY accept)::numeric, 2) AS accept_p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY accept)::numeric, 2) AS accept_p95
  FROM steps GROUP BY steps.minute ORDER BY steps.minute;
