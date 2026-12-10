-- Keeps the Cash Out menu and the admin wallet Activity list fast as the history grows.
CREATE INDEX IF NOT EXISTS idx_wallet_cashouts_created ON wallet_cashouts USING btree (created_at DESC);
CREATE INDEX IF NOT EXISTS idx_wallet_cashouts_status_created ON wallet_cashouts USING btree (status, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_wallet_cashouts_agent_paid ON wallet_cashouts USING btree (agent_id, paid_at DESC) WHERE (status = 'PAID');
-- The admin wallet Activity list reads the newest agent cash-out payments on every refresh.
CREATE INDEX IF NOT EXISTS idx_wallet_entries_cashout_paid ON wallet_entries USING btree (created_at DESC) WHERE (kind = 'CASHOUT_PAID');
