-- Business wallet withdrawals (to mobile money or a bank account), paid from the wallet account.
CREATE TABLE business_withdrawals (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    amount_minor bigint NOT NULL,
    fee_minor bigint NOT NULL,
    method varchar(10) NOT NULL,                             -- momo, bank
    provider_id varchar(40) NOT NULL,
    destination varchar(60) NOT NULL,
    holder_name varchar(150),
    status varchar(10) NOT NULL DEFAULT 'PENDING',           -- PENDING, REVIEW, COMPLETED, FAILED
    monime_payout_id varchar(80),
    failure_reason varchar(450),
    attempts int NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz
);
CREATE INDEX idx_business_withdrawals_user ON business_withdrawals (user_id, created_at DESC);
CREATE INDEX idx_business_withdrawals_open ON business_withdrawals (created_at) WHERE status IN ('PENDING', 'REVIEW');

ALTER TABLE business_wallet_entries ADD COLUMN withdrawal_id uuid;
