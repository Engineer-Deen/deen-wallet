-- Partner money model: the customer pays the fee on top, the business receives exactly the amount and pays nothing unless an admin agrees a share.
-- The part of the fee that covers the provider's payout charge is kept hidden in the wallet account (payout_reserve_minor) and used when the business withdraws.
ALTER TABLE business_accounts ADD COLUMN customer_fee_bps int NOT NULL DEFAULT 200;      -- added on top for the customer (200 = 2%)
ALTER TABLE business_accounts ADD COLUMN withdraw_fee_bps int NOT NULL DEFAULT 0;        -- the share of the payout charge the business pays itself (0 = free for the business)
ALTER TABLE business_accounts ADD COLUMN payout_reserve_minor bigint NOT NULL DEFAULT 0; -- hidden reserve for payout charges, not part of the business balance
ALTER TABLE business_accounts ADD COLUMN account_ref varchar(24) UNIQUE;                 -- the Account ID (acct_...) every API call must send
UPDATE business_accounts SET fee_bps = 0;                                                -- fee_bps is now only what the business pays on a deposit (default none)

ALTER TABLE business_deposits ADD COLUMN customer_fee_bps int NOT NULL DEFAULT 0;
ALTER TABLE business_deposits ADD COLUMN customer_fee_minor bigint NOT NULL DEFAULT 0;
ALTER TABLE business_deposits ADD COLUMN reserve_minor bigint NOT NULL DEFAULT 0;

ALTER TABLE business_withdrawals ADD COLUMN reserve_used_minor bigint NOT NULL DEFAULT 0;

-- Keys now carry the Account ID. Any key made before this change is closed.
ALTER TABLE business_api_keys ALTER COLUMN key_prefix TYPE varchar(40);
UPDATE business_api_keys SET status = 'REVOKED', revoked_at = now() WHERE status = 'ACTIVE';
