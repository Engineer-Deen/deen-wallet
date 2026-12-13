-- Crypto cash out: a customer turns USDT/USDC into cash paid by an agent.
-- crypto_treasury: the DeenWallet wallet (one per network) that receives the customers' coin, made on first use.
CREATE TABLE crypto_treasury (
    chain character varying(12) NOT NULL PRIMARY KEY,
    provider_wallet_id character varying(120) NOT NULL,
    address character varying(120) NOT NULL,
    created_at timestamp with time zone NOT NULL DEFAULT now()
);

-- crypto_cashouts: one row per request; status NEW, SENT, FUNDING, CREDITED, DONE, DONE_WALLET, FAILED or REVIEW.
CREATE TABLE crypto_cashouts (
    id uuid NOT NULL PRIMARY KEY,
    user_id uuid NOT NULL,
    request_id uuid NOT NULL,
    asset character varying(8) NOT NULL,
    chain character varying(12) NOT NULL,
    crypto_micro bigint NOT NULL,
    rate numeric(18,6) NOT NULL,
    fee_pct numeric(8,4) NOT NULL,
    value_minor bigint NOT NULL,
    cash_minor bigint NOT NULL,
    cashfee_minor bigint NOT NULL,
    credit_minor bigint NOT NULL,
    status character varying(12) NOT NULL DEFAULT 'NEW',
    monime_transfer_id character varying(120),
    cashout_id uuid,
    failure_reason character varying(500),
    attempts integer NOT NULL DEFAULT 0,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    updated_at timestamp with time zone NOT NULL DEFAULT now(),
    CONSTRAINT crypto_cashouts_request_key UNIQUE (user_id, request_id)
);
CREATE INDEX idx_crypto_cashouts_status ON crypto_cashouts USING btree (status, created_at);
