-- Sending and withdrawing from a crypto virtual account. A send or withdrawal is a negative ledger row that holds the money first
-- (PENDING), then becomes SENT, or FAILED (the hold is released), or REVIEW (HoneyCoin did not answer: the money stays held until it is checked).
ALTER TABLE crypto_account_entries ADD COLUMN to_address character varying(120);
ALTER TABLE crypto_account_entries ADD COLUMN provider_ref character varying(120);
ALTER TABLE crypto_account_entries ADD COLUMN request_id uuid;
ALTER TABLE crypto_account_entries ADD COLUMN withdrawal_id uuid;
ALTER TABLE crypto_account_entries ADD COLUMN failure_reason character varying(300);
ALTER TABLE crypto_account_entries ADD COLUMN updated_at timestamp with time zone DEFAULT now() NOT NULL;
CREATE UNIQUE INDEX uq_crypto_entries_request ON crypto_account_entries USING btree (user_id, request_id) WHERE request_id IS NOT NULL;
CREATE INDEX idx_crypto_entries_open ON crypto_account_entries USING btree (status, created_at) WHERE status IN ('PENDING', 'REVIEW');
