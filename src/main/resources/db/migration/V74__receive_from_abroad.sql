-- Receive from Abroad: a permanent payment link per customer; people in pawaPay countries pay it in their own currency
-- and the customer's DeenWallet balance is credited in leones.

CREATE TABLE abroad_links (
    id uuid NOT NULL PRIMARY KEY,
    user_id uuid NOT NULL,
    slug character varying(24) NOT NULL,
    display_name character varying(120) NOT NULL,
    active boolean DEFAULT true NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    replaced_at timestamp with time zone,
    CONSTRAINT abroad_links_slug_key UNIQUE (slug)
);
-- One live link per customer. An old link is switched off (active = false) when the customer makes a new one.
CREATE UNIQUE INDEX uq_abroad_links_user_active ON abroad_links (user_id) WHERE active;

-- Exchange rates: SLE per 1 unit of the currency. market_rate comes from the rate feed; the customer rate is
-- market_rate less the margin, unless override_rate is set (then override_rate is used exactly as typed).
CREATE TABLE abroad_rates (
    currency character varying(3) NOT NULL PRIMARY KEY,
    market_rate numeric(24,8),
    margin_percent numeric(6,3),
    override_rate numeric(24,8),
    fetched_at timestamp with time zone,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);

CREATE TABLE abroad_payments (
    id uuid NOT NULL PRIMARY KEY,
    link_id uuid NOT NULL,
    user_id uuid NOT NULL,
    -- PENDING, COMPLETED, FAILED, REVIEW (the amount pawaPay reports does not match what we asked for: nothing is credited until an admin checks)
    status character varying(16) NOT NULL,
    send_amount numeric(20,2) NOT NULL,
    send_currency character varying(3) NOT NULL,
    rate numeric(24,8) NOT NULL,
    -- what the customer is credited, in minor units of SLE (1 SLE = 100)
    receive_minor bigint NOT NULL,
    country character varying(3) NOT NULL,
    provider character varying(40) NOT NULL,
    auth_type character varying(20),
    payer_phone character varying(24) NOT NULL,
    sender_name character varying(80) NOT NULL,
    -- created and saved BEFORE pawaPay is called, so a retry can never charge twice
    deposit_id uuid NOT NULL,
    deposit_status character varying(24),
    provider_txn_id character varying(100),
    auth_url text,
    failure_code character varying(64),
    failure_message character varying(500),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone,
    CONSTRAINT abroad_payments_deposit_id_key UNIQUE (deposit_id),
    CONSTRAINT abroad_payments_send_amount_check CHECK (send_amount > 0),
    CONSTRAINT abroad_payments_receive_check CHECK (receive_minor > 0)
);
CREATE INDEX idx_abroad_payments_user ON abroad_payments (user_id, created_at DESC);
CREATE INDEX idx_abroad_payments_open ON abroad_payments (updated_at) WHERE status = 'PENDING';
CREATE INDEX idx_abroad_payments_created ON abroad_payments (created_at DESC);
