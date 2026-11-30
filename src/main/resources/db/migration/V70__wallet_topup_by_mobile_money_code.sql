-- Adding money by mobile money uses a payment code (a USSD code the customer dials) instead of a checkout page:
-- the provider's code id, the USSD code shown to the customer, and the number that pays.
ALTER TABLE customer_wallet_entries ADD COLUMN payment_code_id character varying(100);

ALTER TABLE customer_wallet_entries ADD COLUMN ussd_code character varying(60);

ALTER TABLE customer_wallet_entries ADD COLUMN payer_phone character varying(20);

CREATE UNIQUE INDEX uq_cwe_payment_code ON customer_wallet_entries USING btree (payment_code_id) WHERE (payment_code_id IS NOT NULL);
