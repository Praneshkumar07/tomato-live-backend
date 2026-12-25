CREATE INDEX IF NOT EXISTS idx_dispatch_offers_rider_status_exp
    ON dispatch_offers (rider_id, status, expires_at);

CREATE INDEX IF NOT EXISTS idx_dispatch_offers_status_exp
    ON dispatch_offers (status, expires_at);

CREATE INDEX IF NOT EXISTS idx_dispatch_offers_order_status_exp
    ON dispatch_offers (order_id, status, expires_at);
