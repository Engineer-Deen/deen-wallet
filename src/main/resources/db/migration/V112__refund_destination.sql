-- Where an automatic refund of a failed payout goes. WALLET = the customer's DeenWallet balance. Set at the moment the payout fails, so transfers that failed
-- before this version (and are waiting for an admin) are never refunded automatically.
ALTER TABLE transactions ADD COLUMN IF NOT EXISTS refund_destination varchar(10);
