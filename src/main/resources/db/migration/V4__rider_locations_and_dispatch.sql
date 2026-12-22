ALTER TABLE orders
    ADD COLUMN dispatch_round INTEGER NOT NULL DEFAULT 1,
    ADD COLUMN dispatch_retry_at DATETIME(6),
    ADD COLUMN dispatch_failures INTEGER NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_orders_dispatch_round CHECK (dispatch_round > 0),
    ADD CONSTRAINT chk_orders_dispatch_failures CHECK (dispatch_failures >= 0);

CREATE INDEX idx_orders_dispatch_due ON orders(status, dispatch_retry_at, rider_id);

ALTER TABLE offer
    ADD COLUMN dispatch_round INTEGER NOT NULL DEFAULT 1,
    ADD CONSTRAINT chk_offer_dispatch_round CHECK (dispatch_round > 0);

CREATE INDEX idx_offer_expiry ON offer(status, expires_at);
CREATE INDEX idx_offer_order_round ON offer(order_id, dispatch_round, rider_id);
