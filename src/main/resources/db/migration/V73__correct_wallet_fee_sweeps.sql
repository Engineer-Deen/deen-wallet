-- Only DeenWallet's own 1% is earned money. The 1% paid on top when adding money, and the 1% Monime keeps at a payout or a collection, are Monime's.
-- This fixes the moves that were written but NOT sent yet (monime_transfer_id is empty). Moves already sent are left exactly as they are.

-- Add money: the whole fee was Monime's.
UPDATE wallet_sweeps
   SET status = 'CANCELLED', failure_reason = 'Monime fee, not DeenWallet earnings', updated_at = now()
 WHERE ref LIKE 'fee-%' AND status IN ('PENDING', 'REVIEW') AND monime_transfer_id IS NULL;

-- Transfers from the balance and payment links into the balance: move only DeenWallet's own part.
WITH t AS (
    SELECT id, deen_wallet_fee_value FROM transactions
    UNION ALL
    SELECT id, deen_wallet_fee_value FROM transactions_archive
)
UPDATE wallet_sweeps s
   SET amount_minor = t.deen_wallet_fee_value,
       attempts = CASE WHEN s.status = 'REVIEW' THEN 0 ELSE s.attempts END,
       status = 'PENDING', failure_reason = NULL, updated_at = now()
  FROM t
 WHERE s.status IN ('PENDING', 'REVIEW') AND s.monime_transfer_id IS NULL
   AND t.deen_wallet_fee_value > 0
   AND s.ref IN ('wtfee-' || t.id::text, 'wlfee-' || t.id::text);

WITH t AS (
    SELECT id, deen_wallet_fee_value FROM transactions
    UNION ALL
    SELECT id, deen_wallet_fee_value FROM transactions_archive
)
UPDATE wallet_sweeps s
   SET status = 'CANCELLED', failure_reason = 'No DeenWallet share in this fee', updated_at = now()
  FROM t
 WHERE s.status IN ('PENDING', 'REVIEW') AND s.monime_transfer_id IS NULL
   AND COALESCE(t.deen_wallet_fee_value, 0) <= 0
   AND s.ref IN ('wtfee-' || t.id::text, 'wlfee-' || t.id::text);
