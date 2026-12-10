-- DeenWallet Cash Out: a customer asks for cash and a DeenWallet agent (an admin) pays it in person.
-- The amount (and fee) is taken from the customer's balance in the same transaction that writes the row, so it is held.
-- OPEN becomes PAID (the agent paid), CANCELLED (the customer changed their mind) or EXPIRED (not collected in time); the last two give the money back.
CREATE TABLE wallet_cashouts (
    id uuid NOT NULL,
    customer_id uuid NOT NULL,
    amount_minor bigint NOT NULL,
    fee_minor bigint DEFAULT 0 NOT NULL,
    code character varying(6) NOT NULL,
    status character varying(10) DEFAULT 'OPEN'::character varying NOT NULL,
    request_id character varying(64) NOT NULL,
    agent_id uuid,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    paid_at timestamp with time zone,
    closed_at timestamp with time zone,
    CONSTRAINT wallet_cashouts_pkey PRIMARY KEY (id),
    CONSTRAINT wallet_cashouts_amount_check CHECK ((amount_minor > 0)),
    CONSTRAINT wallet_cashouts_fee_check CHECK ((fee_minor >= 0))
);

-- A double tap with the same request id can never create a second request.
CREATE UNIQUE INDEX uq_wallet_cashouts_request ON wallet_cashouts USING btree (customer_id, request_id);

-- Two open requests can never share a code, and one customer has at most one open request.
CREATE UNIQUE INDEX uq_wallet_cashouts_open_code ON wallet_cashouts USING btree (code) WHERE (status = 'OPEN');

CREATE UNIQUE INDEX uq_wallet_cashouts_open_customer ON wallet_cashouts USING btree (customer_id) WHERE (status = 'OPEN');

CREATE INDEX idx_wallet_cashouts_open_expiry ON wallet_cashouts USING btree (expires_at) WHERE (status = 'OPEN');
