-- Schema compatible with PostgreSQL and H2 (MODE=PostgreSQL)

CREATE TABLE merchants (
    id            UUID         PRIMARY KEY,
    name          VARCHAR(120) NOT NULL,
    email         VARCHAR(160) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    role          VARCHAR(20)  NOT NULL,
    pix_key       VARCHAR(140) NOT NULL,
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uk_merchants_email UNIQUE (email)
);

CREATE TABLE wallets (
    id            UUID        PRIMARY KEY,
    merchant_id   UUID        NOT NULL,
    balance_cents BIGINT      NOT NULL,
    version       BIGINT      NOT NULL DEFAULT 0,
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uk_wallets_merchant UNIQUE (merchant_id),
    CONSTRAINT fk_wallets_merchant FOREIGN KEY (merchant_id) REFERENCES merchants (id),
    CONSTRAINT ck_wallets_balance_non_negative CHECK (balance_cents >= 0)
);

CREATE TABLE charges (
    id             UUID          PRIMARY KEY,
    txid           VARCHAR(35)   NOT NULL,
    merchant_id    UUID          NOT NULL,
    amount_cents   BIGINT        NOT NULL,
    description    VARCHAR(255),
    status         VARCHAR(20)   NOT NULL,
    pix_payload    VARCHAR(1024) NOT NULL,
    expires_at     TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at     TIMESTAMP WITH TIME ZONE NOT NULL,
    paid_at        TIMESTAMP WITH TIME ZONE,
    refunded_at    TIMESTAMP WITH TIME ZONE,
    end_to_end_id  VARCHAR(64),
    version        BIGINT        NOT NULL DEFAULT 0,
    CONSTRAINT uk_charges_txid UNIQUE (txid),
    CONSTRAINT fk_charges_merchant FOREIGN KEY (merchant_id) REFERENCES merchants (id)
);
CREATE INDEX idx_charges_merchant_created ON charges (merchant_id, created_at);
CREATE INDEX idx_charges_status_expires ON charges (status, expires_at);

CREATE TABLE ledger_entries (
    id                  UUID         PRIMARY KEY,
    wallet_id           UUID         NOT NULL,
    merchant_id         UUID         NOT NULL,
    charge_id           UUID,
    type                VARCHAR(30)  NOT NULL,
    amount_cents        BIGINT       NOT NULL,
    balance_after_cents BIGINT       NOT NULL,
    description         VARCHAR(255),
    created_at          TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_ledger_wallet FOREIGN KEY (wallet_id) REFERENCES wallets (id)
);
CREATE INDEX idx_ledger_merchant_created ON ledger_entries (merchant_id, created_at);

CREATE TABLE idempotency_keys (
    id              UUID          PRIMARY KEY,
    merchant_id     UUID          NOT NULL,
    idempotency_key VARCHAR(128)  NOT NULL,
    request_hash    VARCHAR(64)   NOT NULL,
    response_status INTEGER       NOT NULL,
    response_body   VARCHAR(20000) NOT NULL,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    expires_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uk_idempotency_merchant_key UNIQUE (merchant_id, idempotency_key)
);

CREATE TABLE outbox_events (
    id           UUID         PRIMARY KEY,
    merchant_id  UUID         NOT NULL,
    aggregate_id VARCHAR(64)  NOT NULL,
    event_type   VARCHAR(60)  NOT NULL,
    payload      VARCHAR(8000) NOT NULL,
    created_at   TIMESTAMP WITH TIME ZONE NOT NULL,
    processed_at TIMESTAMP WITH TIME ZONE,
    attempts     INTEGER      NOT NULL DEFAULT 0
);
CREATE INDEX idx_outbox_pending ON outbox_events (processed_at, created_at);

CREATE TABLE webhook_subscriptions (
    id          UUID         PRIMARY KEY,
    merchant_id UUID         NOT NULL,
    url         VARCHAR(500) NOT NULL,
    secret      VARCHAR(128) NOT NULL,
    events      VARCHAR(255) NOT NULL,
    active      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_subscriptions_merchant FOREIGN KEY (merchant_id) REFERENCES merchants (id)
);
CREATE INDEX idx_subscriptions_merchant ON webhook_subscriptions (merchant_id);

CREATE TABLE webhook_deliveries (
    id              UUID         PRIMARY KEY,
    subscription_id UUID         NOT NULL,
    merchant_id     UUID         NOT NULL,
    event_id        UUID         NOT NULL,
    event_type      VARCHAR(60)  NOT NULL,
    payload         VARCHAR(8000) NOT NULL,
    status          VARCHAR(20)  NOT NULL,
    attempts        INTEGER      NOT NULL DEFAULT 0,
    max_attempts    INTEGER      NOT NULL,
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL,
    last_status_code INTEGER,
    last_error      VARCHAR(500),
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    delivered_at    TIMESTAMP WITH TIME ZONE,
    version         BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT fk_deliveries_subscription FOREIGN KEY (subscription_id) REFERENCES webhook_subscriptions (id),
    CONSTRAINT uk_delivery_event_subscription UNIQUE (event_id, subscription_id)
);
CREATE INDEX idx_deliveries_merchant_created ON webhook_deliveries (merchant_id, created_at);
CREATE INDEX idx_deliveries_due ON webhook_deliveries (status, next_attempt_at);

CREATE TABLE psp_webhook_events (
    event_id     VARCHAR(80) NOT NULL PRIMARY KEY,
    event_type   VARCHAR(60) NOT NULL,
    txid         VARCHAR(35) NOT NULL,
    processed_at TIMESTAMP WITH TIME ZONE NOT NULL
);
