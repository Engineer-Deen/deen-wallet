-- A saved bank account is now unique per service (Send Money, DeenWallet wallet, withdrawals), like saved mobile numbers already are.
DROP INDEX IF EXISTS uq_saved_bank_recipient;
CREATE UNIQUE INDEX uq_saved_bank_recipient ON saved_recipients
    USING btree (user_id, bank_provider_id, bank_account_number, COALESCE(purpose, 'SEND'::character varying))
    WHERE ((recipient_type)::text = 'BANK'::text);
