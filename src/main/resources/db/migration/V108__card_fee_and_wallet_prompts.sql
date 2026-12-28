ALTER TABLE business_accounts ADD COLUMN card_fee_bps int NOT NULL DEFAULT 250;

CREATE TABLE business_pay_prompts (
    id uuid PRIMARY KEY,
    payment_request_id uuid NOT NULL,
    transaction_id uuid NOT NULL,
    payer_user_id uuid NOT NULL,
    business_user_id uuid NOT NULL,
    business_name varchar(120) NOT NULL,
    amount_minor bigint NOT NULL,
    status varchar(12) NOT NULL DEFAULT 'PENDING',
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    decided_at timestamptz
);
CREATE INDEX business_pay_prompts_payer ON business_pay_prompts (payer_user_id, status);
CREATE INDEX business_pay_prompts_tx ON business_pay_prompts (transaction_id);
CREATE INDEX business_pay_prompts_req ON business_pay_prompts (payment_request_id, status);
