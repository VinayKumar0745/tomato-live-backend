-- V1: Initial Tomato Live Schema
-- Enforces idempotency, single-assignment-per-order, rider capacity invariants, and transactional outbox.

CREATE TABLE users (
    id              VARCHAR(64) PRIMARY KEY,
    email           VARCHAR(255) NOT NULL UNIQUE,
    password_hash   VARCHAR(255) NOT NULL,
    role            VARCHAR(32) NOT NULL,
    full_name       VARCHAR(255) NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE restaurants (
    id              VARCHAR(64) PRIMARY KEY,
    owner_user_id   VARCHAR(64) NOT NULL REFERENCES users(id),
    name            VARCHAR(255) NOT NULL,
    lat             DOUBLE PRECISION NOT NULL,
    lng             DOUBLE PRECISION NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_restaurants_owner ON restaurants(owner_user_id);

CREATE TABLE riders (
    id                  VARCHAR(64) PRIMARY KEY,
    user_id             VARCHAR(64) NOT NULL UNIQUE REFERENCES users(id),
    max_capacity        INTEGER NOT NULL DEFAULT 2,
    active_assignments  INTEGER NOT NULL DEFAULT 0,
    is_online           BOOLEAN NOT NULL DEFAULT FALSE,
    last_lat            DOUBLE PRECISION,
    last_lng            DOUBLE PRECISION,
    last_ping_at        TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_rider_capacity_positive CHECK (max_capacity > 0),
    CONSTRAINT chk_rider_active_bounds CHECK (active_assignments >= 0 AND active_assignments <= max_capacity)
);

CREATE INDEX idx_riders_online_capacity ON riders(is_online, active_assignments, max_capacity);

CREATE TABLE orders (
    id              VARCHAR(64) PRIMARY KEY,
    customer_id     VARCHAR(64) NOT NULL REFERENCES users(id),
    restaurant_id   VARCHAR(64) NOT NULL REFERENCES restaurants(id),
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash    VARCHAR(64) NOT NULL,
    status          VARCHAR(32) NOT NULL,
    payment_status  VARCHAR(32) NOT NULL,
    total_amount    NUMERIC(12, 2) NOT NULL,
    delivery_lat    DOUBLE PRECISION NOT NULL,
    delivery_lng    DOUBLE PRECISION NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_orders_customer_idempotency UNIQUE (customer_id, idempotency_key)
);

CREATE INDEX idx_orders_customer ON orders(customer_id);
CREATE INDEX idx_orders_restaurant ON orders(restaurant_id);
CREATE INDEX idx_orders_status ON orders(status);

CREATE TABLE order_items (
    id          VARCHAR(64) PRIMARY KEY,
    order_id    VARCHAR(64) NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    item_name   VARCHAR(255) NOT NULL,
    quantity    INTEGER NOT NULL CHECK (quantity > 0),
    unit_price  NUMERIC(12, 2) NOT NULL CHECK (unit_price >= 0)
);

CREATE INDEX idx_order_items_order ON order_items(order_id);

CREATE TABLE order_status_history (
    id          VARCHAR(64) PRIMARY KEY,
    order_id    VARCHAR(64) NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    from_status VARCHAR(32),
    to_status   VARCHAR(32) NOT NULL,
    changed_by  VARCHAR(64) NOT NULL,
    changed_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_order_history_order ON order_status_history(order_id, changed_at);

CREATE TABLE payments (
    id          VARCHAR(64) PRIMARY KEY,
    order_id    VARCHAR(64) NOT NULL UNIQUE REFERENCES orders(id),
    amount      NUMERIC(12, 2) NOT NULL,
    status      VARCHAR(32) NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE payment_webhook_events (
    id           VARCHAR(64) PRIMARY KEY,
    event_id     VARCHAR(128) NOT NULL UNIQUE,
    event_type   VARCHAR(64) NOT NULL,
    order_id     VARCHAR(64) NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE dispatch_outbox (
    id              VARCHAR(64) PRIMARY KEY,
    order_id        VARCHAR(64) NOT NULL REFERENCES orders(id),
    event_type      VARCHAR(64) NOT NULL,
    payload         TEXT NOT NULL,
    status          VARCHAR(32) NOT NULL,
    retry_count     INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    published_at    TIMESTAMPTZ
);

CREATE INDEX idx_dispatch_outbox_pending ON dispatch_outbox(status, next_attempt_at);

CREATE TABLE rider_offers (
    id          VARCHAR(64) PRIMARY KEY,
    order_id    VARCHAR(64) NOT NULL REFERENCES orders(id),
    rider_id    VARCHAR(64) NOT NULL REFERENCES riders(id),
    status      VARCHAR(32) NOT NULL,
    distance_km DOUBLE PRECISION NOT NULL,
    expires_at  TIMESTAMPTZ NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_rider_offer_order_rider UNIQUE (order_id, rider_id)
);

CREATE INDEX idx_rider_offers_expiry ON rider_offers(status, expires_at);
CREATE INDEX idx_rider_offers_rider ON rider_offers(rider_id, status);

CREATE TABLE rider_assignments (
    id           VARCHAR(64) PRIMARY KEY,
    order_id     VARCHAR(64) NOT NULL UNIQUE REFERENCES orders(id),
    rider_id     VARCHAR(64) NOT NULL REFERENCES riders(id),
    status       VARCHAR(32) NOT NULL,
    assigned_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ
);

CREATE INDEX idx_rider_assignments_rider ON rider_assignments(rider_id, status);
