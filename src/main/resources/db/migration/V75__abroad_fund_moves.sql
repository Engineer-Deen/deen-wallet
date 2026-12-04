-- Receive from Abroad: the log of money moved by hand from pawaPay into the DeenWallet wallet account at Monime.
CREATE TABLE abroad_fund_moves (
    id uuid NOT NULL PRIMARY KEY,
    -- SLE that was put into the Monime wallet account, in minor units (1 SLE = 100)
    amount_minor bigint NOT NULL,
    -- optional: what left pawaPay for it (for example GHS 5000.00)
    source_currency character varying(3),
    source_amount numeric(20,2),
    reference character varying(120),
    note character varying(300),
    created_by uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT abroad_fund_moves_amount_check CHECK (amount_minor > 0)
);
CREATE INDEX idx_abroad_fund_moves_created ON abroad_fund_moves (created_at DESC);
