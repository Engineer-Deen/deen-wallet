-- Adding money by mobile money no longer asks for the paying number: the USSD code can be dialled from any Orange or Africell number.
DROP INDEX IF EXISTS uq_cwe_payer_phone;
ALTER TABLE customer_wallet_entries DROP COLUMN IF EXISTS payer_phone;
