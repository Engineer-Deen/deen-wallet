-- Money an admin or super admin sends to a DeenWallet customer's balance (free). One row per send; the row is written in the same
-- transaction that takes the money from the sender, then the amount is moved at the payment provider from the main account to the
-- customer wallet account, and only then is the customer credited.
CREATE TABLE wallet_customer_transfers (
    id uuid NOT NULL,
    sender_id uuid NOT NULL,
    customer_id uuid NOT NULL,
    amount_value bigint NOT NULL,
    currency character varying(3) DEFAULT 'SLE'::character varying NOT NULL,
    status character varying(12) DEFAULT 'PENDING'::character varying NOT NULL,
    monime_transfer_id character varying(100),
    failure_reason character varying(500),
    note character varying(150),
    request_id character varying(64) NOT NULL,
    attempts integer DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone,
    CONSTRAINT wallet_customer_transfers_pkey PRIMARY KEY (id),
    CONSTRAINT wallet_customer_transfers_amount_check CHECK ((amount_value > 0))
);

-- A double tap or a retry with the same request id can never create a second transfer.
CREATE UNIQUE INDEX uq_wallet_customer_transfers_request ON wallet_customer_transfers USING btree (sender_id, request_id);

CREATE INDEX idx_wallet_customer_transfers_sender ON wallet_customer_transfers USING btree (sender_id, created_at DESC);

CREATE INDEX idx_wallet_customer_transfers_open ON wallet_customer_transfers USING btree (created_at) WHERE (status IN ('PENDING', 'REVIEW'));
