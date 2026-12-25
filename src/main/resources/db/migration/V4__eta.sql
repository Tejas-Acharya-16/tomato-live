-- For the ETA: what else a rider is carrying, and how long this kitchen's last orders took.
CREATE INDEX orders_carried       ON orders(rider_id) WHERE status IN ('READY', 'PICKED_UP') AND rider_id IS NOT NULL;
CREATE INDEX orders_of_restaurant ON orders(restaurant_id, created_at DESC);
