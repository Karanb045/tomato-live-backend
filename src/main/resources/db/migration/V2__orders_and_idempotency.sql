ALTER TABLE order_idempotency
    MODIFY COLUMN idempotency_key VARCHAR(255)
        CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL;

ALTER TABLE order_idempotency
    ADD COLUMN response_status VARCHAR(20) NOT NULL DEFAULT 'PLACED',
    ADD COLUMN response_total INTEGER NOT NULL DEFAULT 0;

CREATE INDEX idx_orders_customer_created ON orders(customer_id, created_at);
CREATE INDEX idx_orders_restaurant_created ON orders(restaurant_id, created_at);
CREATE INDEX idx_orders_rider_created ON orders(rider_id, created_at);
CREATE INDEX idx_order_events_order_created ON order_events(order_id, created_at);
