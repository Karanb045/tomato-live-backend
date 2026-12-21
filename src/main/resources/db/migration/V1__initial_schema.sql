CREATE TABLE app_user (
    id CHAR(36) NOT NULL PRIMARY KEY,
    username VARCHAR(255) NOT NULL UNIQUE,
    password_hash VARCHAR(255),
    role ENUM('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN') NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE restaurant (
    id CHAR(36) NOT NULL PRIMARY KEY,
    lat DOUBLE NOT NULL,
    lng DOUBLE NOT NULL,
    CONSTRAINT fk_restaurant_user FOREIGN KEY (id) REFERENCES app_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE rider (
    id CHAR(36) NOT NULL PRIMARY KEY,
    lat DOUBLE,
    lng DOUBLE,
    capacity INTEGER NOT NULL DEFAULT 2,
    current_load INTEGER NOT NULL DEFAULT 0,
    reserved_load INTEGER NOT NULL DEFAULT 0,
    online BOOLEAN NOT NULL DEFAULT TRUE,
    CHECK (capacity >= 0),
    CHECK (current_load >= 0),
    CHECK (reserved_load >= 0),
    CHECK (current_load + reserved_load <= capacity),
    CONSTRAINT fk_rider_user FOREIGN KEY (id) REFERENCES app_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE customer (
    id CHAR(36) NOT NULL PRIMARY KEY,
    CONSTRAINT fk_customer_user FOREIGN KEY (id) REFERENCES app_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE orders (
    id CHAR(36) NOT NULL PRIMARY KEY,
    customer_id CHAR(36) NOT NULL,
    restaurant_id CHAR(36) NOT NULL,
    rider_id CHAR(36),
    status ENUM('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED') NOT NULL,
    payment_status ENUM('PENDING', 'PAID') NOT NULL DEFAULT 'PENDING',
    total INTEGER NOT NULL,
    delivery_lat DOUBLE NOT NULL,
    delivery_lng DOUBLE NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_order_customer FOREIGN KEY (customer_id) REFERENCES app_user(id),
    CONSTRAINT fk_order_restaurant FOREIGN KEY (restaurant_id) REFERENCES app_user(id),
    CONSTRAINT fk_order_rider FOREIGN KEY (rider_id) REFERENCES rider(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE order_items (
    id CHAR(36) NOT NULL PRIMARY KEY,
    order_id CHAR(36) NOT NULL,
    name VARCHAR(255) NOT NULL,
    qty INTEGER NOT NULL CHECK (qty > 0),
    price INTEGER NOT NULL CHECK (price >= 0),
    CONSTRAINT fk_order_item_order FOREIGN KEY (order_id) REFERENCES orders(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE order_events (
    id CHAR(36) NOT NULL PRIMARY KEY,
    order_id CHAR(36) NOT NULL,
    type VARCHAR(100) NOT NULL,
    data JSON NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_order_event_order FOREIGN KEY (order_id) REFERENCES orders(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE order_idempotency (
    customer_id CHAR(36) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    body_hash CHAR(64) NOT NULL,
    order_id CHAR(36) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (customer_id, idempotency_key),
    CONSTRAINT fk_order_idempotency_customer FOREIGN KEY (customer_id) REFERENCES app_user(id),
    CONSTRAINT fk_order_idempotency_order FOREIGN KEY (order_id) REFERENCES orders(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE offer (
    id CHAR(36) NOT NULL PRIMARY KEY,
    order_id CHAR(36) NOT NULL,
    rider_id CHAR(36) NOT NULL,
    status ENUM('PENDING', 'ACCEPTED', 'EXPIRED', 'CANCELLED') NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    live_order_id CHAR(36) GENERATED ALWAYS AS (
        CASE WHEN status IN ('PENDING', 'ACCEPTED') THEN order_id ELSE NULL END
    ) STORED,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY one_live_offer_per_order (live_order_id),
    CONSTRAINT fk_offer_order FOREIGN KEY (order_id) REFERENCES orders(id),
    CONSTRAINT fk_offer_rider FOREIGN KEY (rider_id) REFERENCES rider(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE payment_event (
    id CHAR(36) NOT NULL PRIMARY KEY,
    event_id VARCHAR(255) NOT NULL UNIQUE,
    order_id CHAR(36) NOT NULL,
    amount INTEGER NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_payment_event_order FOREIGN KEY (order_id) REFERENCES orders(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE dispatch_outbox (
    id CHAR(36) NOT NULL PRIMARY KEY,
    order_id CHAR(36) NOT NULL,
    payload JSON NOT NULL,
    published_at DATETIME(6),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_dispatch_outbox_order FOREIGN KEY (order_id) REFERENCES orders(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
