-- A refund that fails is rolled back to "Failed payout" so it can be tried again. Each try needs its own provider idempotency key.
ALTER TABLE transactions ADD COLUMN IF NOT EXISTS refund_attempt integer DEFAULT 0 NOT NULL;
