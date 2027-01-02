-- The most a business wallet may hold (minor units). 0 means no limit is set.
ALTER TABLE business_accounts ADD COLUMN IF NOT EXISTS max_balance_minor bigint NOT NULL DEFAULT 0;
