-- A business can be blocked from taking deposits and making withdrawals (the account stays open) while a complaint is investigated.
ALTER TABLE business_accounts ADD COLUMN money_blocked boolean NOT NULL DEFAULT false;
ALTER TABLE business_accounts ADD COLUMN block_reason varchar(300);
ALTER TABLE business_accounts ADD COLUMN blocked_at timestamptz;
ALTER TABLE business_accounts ADD COLUMN blocked_by uuid;

-- Money taken from a business wallet by an admin (moved to the DeenWallet main account), with the reason the owner was given.
CREATE TABLE business_seizures (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    amount_minor bigint NOT NULL CHECK (amount_minor > 0),
    reason varchar(300) NOT NULL,
    reference varchar(20) NOT NULL,
    admin_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_business_seizures_user ON business_seizures (user_id, created_at DESC);
