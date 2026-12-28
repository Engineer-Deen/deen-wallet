-- Partner API (deposits): the keys a business uses, the deposits it creates and the ledger of its business wallet.
-- Only a hash of each key is stored; the key itself is shown once, when it is created.
CREATE TABLE business_api_keys (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    label varchar(60) NOT NULL,
    key_prefix varchar(24) NOT NULL,                         -- the first characters, so the owner can tell keys apart
    key_hash varchar(64) NOT NULL UNIQUE,                    -- SHA-256 of the key
    status varchar(10) NOT NULL DEFAULT 'ACTIVE',            -- ACTIVE, REVOKED
    last_used_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    revoked_at timestamptz
);
CREATE INDEX idx_business_api_keys_user ON business_api_keys (user_id);

CREATE TABLE business_deposits (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    reference varchar(64) NOT NULL,                          -- the partner's own order or invoice number
    description varchar(120),
    customer_name varchar(60),
    amount_minor bigint NOT NULL,
    fee_bps int NOT NULL,
    fee_minor bigint NOT NULL,
    net_minor bigint NOT NULL,
    status varchar(10) NOT NULL DEFAULT 'PENDING',           -- PENDING, COMPLETED (expired is worked out from expires_at)
    payment_request_id uuid NOT NULL UNIQUE,
    transaction_id uuid,
    expires_at timestamptz NOT NULL,
    completed_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_business_deposit_reference UNIQUE (user_id, reference)
);
CREATE INDEX idx_business_deposits_user_created ON business_deposits (user_id, created_at DESC);

CREATE TABLE business_wallet_entries (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    kind varchar(20) NOT NULL,                               -- DEPOSIT (withdrawals come later)
    amount_minor bigint NOT NULL,                            -- what the wallet received (after the fee)
    fee_minor bigint NOT NULL DEFAULT 0,
    balance_after bigint NOT NULL,
    deposit_id uuid,
    note varchar(200),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_business_wallet_entries_user_created ON business_wallet_entries (user_id, created_at DESC);
