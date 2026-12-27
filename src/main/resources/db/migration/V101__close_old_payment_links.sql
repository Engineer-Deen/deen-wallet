-- DeenWallet Transfer: payment links now pay into the DeenWallet balance only.
-- Close every old mobile money / bank link that was still open so that nobody can start a payment on it any more.
-- Payments that were already started keep going (they are separate transactions).
UPDATE payment_requests
   SET status = 'CLOSED', closed_at = now(), updated_at = now()
 WHERE dest_type <> 'WALLET' AND status = 'ACTIVE';
