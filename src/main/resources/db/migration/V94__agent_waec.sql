-- Agents who sell WAEC result pins: the request an agent sends (what they do, why), and the admin's decision.
CREATE TABLE agent_waec_access (
    user_id uuid PRIMARY KEY,
    status varchar(10) NOT NULL DEFAULT 'PENDING',
    occupation varchar(200) NOT NULL,
    reason varchar(600) NOT NULL,
    reject_reason varchar(300),
    reviewed_by uuid,
    reviewed_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_agent_waec_access_status ON agent_waec_access (status);

-- One row per sale of WAEC pins by an agent. (agent_id, request_id) is unique so a repeated tap or a retry can never sell twice.
CREATE TABLE agent_waec_sales (
    id uuid PRIMARY KEY,
    agent_id uuid NOT NULL,
    request_id varchar(64) NOT NULL,
    transaction_id uuid,
    transaction_code varchar(24),
    quantity int NOT NULL,
    unit_price_minor bigint NOT NULL,
    gross_minor bigint NOT NULL,
    commission_minor bigint NOT NULL,
    delivery_email varchar(254) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_agent_waec_sales_request UNIQUE (agent_id, request_id)
);
CREATE INDEX idx_agent_waec_sales_agent ON agent_waec_sales (agent_id, created_at DESC);
