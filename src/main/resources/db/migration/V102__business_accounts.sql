-- Businesses that will use the DeenWallet API (deposits first). An approved agent applies from the Agents app (Menu, Developer);
-- an admin approves or rejects. The business wallet stays inactive until the application is approved.
CREATE TABLE business_accounts (
    user_id uuid PRIMARY KEY,
    status varchar(10) NOT NULL DEFAULT 'PENDING',          -- PENDING, APPROVED, REJECTED, SUSPENDED
    business_name varchar(150) NOT NULL,
    business_type varchar(30) NOT NULL,
    website varchar(200),
    description varchar(600) NOT NULL,                       -- what the business does
    purpose varchar(600) NOT NULL,                           -- why it needs the API
    expected_volume varchar(20) NOT NULL,                    -- expected deposits per month
    agreement_version varchar(20) NOT NULL,
    agreement_signed_name varchar(120) NOT NULL,
    agreement_accepted_at timestamptz NOT NULL,
    agreement_ip varchar(64),
    reject_reason varchar(300),
    reviewed_by uuid,
    reviewed_at timestamptz,
    fee_bps int NOT NULL DEFAULT 0,                          -- the partner's deposit fee in basis points (150 = 1.5%), set by an admin
    daily_limit_minor bigint NOT NULL DEFAULT 0,             -- most the partner may collect per day, set by an admin
    balance_minor bigint NOT NULL DEFAULT 0,                 -- the business wallet
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_business_accounts_status ON business_accounts (status);
