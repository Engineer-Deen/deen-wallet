-- A fee move that is a few cents short because the payment provider rounded a charge differently is now sent for what is really
-- there; the difference is written here so it can always be accounted for.
ALTER TABLE wallet_sweeps ADD COLUMN IF NOT EXISTS short_minor BIGINT NOT NULL DEFAULT 0;
