-- Machine-to-machine API keys (only the SHA-256 hash of the key is stored; the raw key is shown once at creation)
CREATE TABLE api_keys (
    id          UUID         PRIMARY KEY,
    merchant_id UUID         NOT NULL,
    name        VARCHAR(100) NOT NULL,
    key_prefix  VARCHAR(24)  NOT NULL,
    key_hash    VARCHAR(64)  NOT NULL,
    active      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    revoked_at  TIMESTAMP WITH TIME ZONE,
    CONSTRAINT uk_api_keys_hash UNIQUE (key_hash),
    CONSTRAINT fk_api_keys_merchant FOREIGN KEY (merchant_id) REFERENCES merchants (id)
);
CREATE INDEX idx_api_keys_merchant ON api_keys (merchant_id);
