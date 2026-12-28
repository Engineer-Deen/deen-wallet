-- Test mode of the Partner API: test keys (dw_test_...) make test deposits that never touch real money or the business wallet.
ALTER TABLE business_api_keys ADD COLUMN livemode boolean NOT NULL DEFAULT true;

ALTER TABLE business_deposits ADD COLUMN test boolean NOT NULL DEFAULT false;
ALTER TABLE business_deposits ALTER COLUMN payment_request_id DROP NOT NULL;   -- a test deposit has no payment page
ALTER TABLE business_deposits DROP CONSTRAINT uq_business_deposit_reference;
ALTER TABLE business_deposits ADD CONSTRAINT uq_business_deposit_reference UNIQUE (user_id, test, reference);
