-- Send Abroad routes no longer have their own minimum and maximum amount.
-- The customer's daily KYC limit is the only limit, so these two columns are not used by anything.
ALTER TABLE cross_border_corridors
    DROP COLUMN IF EXISTS min_send,
    DROP COLUMN IF EXISTS max_send;
