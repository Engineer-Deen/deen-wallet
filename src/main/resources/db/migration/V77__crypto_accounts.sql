-- Crypto virtual accounts: one HoneyCoin wallet (deposit address) per customer per network, and a USDT and/or USDC account on it.
-- The balance of an account is the sum of its credited ledger rows (amount_micro = millionths of a coin, USDT and USDC have 6 decimals).
CREATE TABLE crypto_wallets (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    chain character varying(12) NOT NULL,
    provider_wallet_id character varying(120) NOT NULL,
    address character varying(120) NOT NULL,
    subscribed boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    last_synced_at timestamp with time zone
);
ALTER TABLE crypto_wallets ADD CONSTRAINT crypto_wallets_pkey PRIMARY KEY (id);
ALTER TABLE crypto_wallets ADD CONSTRAINT crypto_wallets_user_chain_key UNIQUE (user_id, chain);
ALTER TABLE crypto_wallets ADD CONSTRAINT crypto_wallets_provider_key UNIQUE (provider_wallet_id);
CREATE INDEX idx_crypto_wallets_address ON crypto_wallets USING btree (lower(address));

CREATE TABLE crypto_accounts (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    wallet_id uuid NOT NULL,
    asset character varying(8) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);
ALTER TABLE crypto_accounts ADD CONSTRAINT crypto_accounts_pkey PRIMARY KEY (id);
ALTER TABLE crypto_accounts ADD CONSTRAINT crypto_accounts_user_asset_key UNIQUE (user_id, asset);
ALTER TABLE crypto_accounts ADD CONSTRAINT crypto_accounts_wallet_fk FOREIGN KEY (wallet_id) REFERENCES crypto_wallets (id);
CREATE INDEX idx_crypto_accounts_wallet ON crypto_accounts USING btree (wallet_id);

CREATE TABLE crypto_account_entries (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    wallet_id uuid NOT NULL,
    asset character varying(8) NOT NULL,
    kind character varying(12) DEFAULT 'DEPOSIT' NOT NULL,
    amount_micro bigint NOT NULL,
    provider_tx_id character varying(120) NOT NULL,
    chain_tx_hash character varying(140),
    from_address character varying(120),
    status character varying(12) DEFAULT 'CREDITED' NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);
ALTER TABLE crypto_account_entries ADD CONSTRAINT crypto_account_entries_pkey PRIMARY KEY (id);
ALTER TABLE crypto_account_entries ADD CONSTRAINT crypto_account_entries_tx_key UNIQUE (wallet_id, provider_tx_id);
ALTER TABLE crypto_account_entries ADD CONSTRAINT crypto_account_entries_wallet_fk FOREIGN KEY (wallet_id) REFERENCES crypto_wallets (id);
CREATE INDEX idx_crypto_entries_user_asset ON crypto_account_entries USING btree (user_id, asset, created_at DESC);
