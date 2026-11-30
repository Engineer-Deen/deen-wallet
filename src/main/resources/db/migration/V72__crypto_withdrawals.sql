-- "Withdraw from crypto wallet": the customer sends USDT/USDC to a one-off deposit address and HoneyCoin pays leones to their
-- Orange Money / Africell Money number. DeenWallet never holds the crypto or the leones, so there is no balance table.
CREATE TABLE crypto_withdrawals (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    reference character varying(24) NOT NULL,
    asset character varying(8) NOT NULL,
    chain character varying(12) NOT NULL,
    crypto_amount character varying(40) NOT NULL,
    operator character varying(12) NOT NULL,
    phone character varying(20) NOT NULL,
    account_name character varying(120) NOT NULL,
    refund_address character varying(120),
    provider_tx_id character varying(100),
    deposit_address character varying(120),
    expected_amount character varying(40),
    expires_at bigint,
    status character varying(12) DEFAULT 'CREATED'::character varying NOT NULL,
    deposit_tx_id character varying(140),
    refund_tx_id character varying(140),
    failure_reason character varying(300),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone
);

ALTER TABLE crypto_withdrawals ADD CONSTRAINT crypto_withdrawals_pkey PRIMARY KEY (id);
ALTER TABLE crypto_withdrawals ADD CONSTRAINT crypto_withdrawals_reference_key UNIQUE (reference);
CREATE INDEX idx_crypto_withdrawals_open ON crypto_withdrawals USING btree (status, created_at) WHERE (status IN ('CREATED', 'PENDING'));
CREATE INDEX idx_crypto_withdrawals_user ON crypto_withdrawals USING btree (user_id, created_at DESC);
