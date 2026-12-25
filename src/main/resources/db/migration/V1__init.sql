-- 1. All actors (customers, restaurants, riders, admins)
CREATE TABLE users (
    id UUID PRIMARY KEY,
    role VARCHAR(20) NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    name VARCHAR(120) NOT NULL,
    lat DOUBLE PRECISION,
    lng DOUBLE PRECISION,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 2. Rider-specific state (capacity & live load)
CREATE TABLE riders (
    user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    capacity INT NOT NULL DEFAULT 2 CHECK (capacity > 0),
    active_orders_count INT NOT NULL DEFAULT 0 CHECK (active_orders_count >= 0 AND active_orders_count <= capacity),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 3. Orders (source of truth for state machine + idempotency)
CREATE TABLE orders (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES users(id),
    restaurant_id UUID NOT NULL REFERENCES users(id),
    assigned_rider_id UUID REFERENCES riders(user_id),
    status VARCHAR(20) NOT NULL CHECK (
        status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')
    ),
    payment_status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (
        payment_status IN ('PENDING', 'SUCCEEDED', 'FAILED')
    ),
    total NUMERIC(10, 2) NOT NULL CHECK (total >= 0),
    delivery_lat DOUBLE PRECISION NOT NULL,
    delivery_lng DOUBLE PRECISION NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    accepted_at TIMESTAMPTZ,
    ready_at TIMESTAMPTZ,
    picked_up_at TIMESTAMPTZ,
    delivered_at TIMESTAMPTZ,
    CONSTRAINT uq_order_customer_idempotency UNIQUE (customer_id, idempotency_key)
);

-- 4. Dispatch offers (30-second window per rider)
CREATE TABLE dispatch_offers (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    rider_id UUID NOT NULL REFERENCES riders(user_id) ON DELETE CASCADE,
    status VARCHAR(20) NOT NULL CHECK (
        status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'DECLINED', 'CANCELLED')
    ),
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_offer_order_rider UNIQUE (order_id, rider_id)
);

CREATE INDEX idx_offers_rider_pending ON dispatch_offers (rider_id, status, expires_at);
CREATE INDEX idx_offers_order_status ON dispatch_offers (order_id, status);

-- 5. Processed payment webhooks (replay & duplicate protection)
CREATE TABLE processed_webhook_events (
    event_id VARCHAR(128) PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id),
    event_type VARCHAR(64) NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


CREATE INDEX IF NOT EXISTS idx_orders_assigned_rider_status
    ON orders (assigned_rider_id, status);

CREATE INDEX IF NOT EXISTS idx_orders_ready_unassigned
    ON orders (status, ready_at)
    WHERE assigned_rider_id IS NULL;
