-- Account type and custom limits of a verified customer, and the "send us more details" requests behind them.
CREATE TABLE IF NOT EXISTS limit_profiles (
    user_id uuid PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    profile character varying(12) NOT NULL,
    daily_limit_minor bigint NOT NULL,
    max_balance_minor bigint NOT NULL,
    note character varying(300),
    set_by uuid,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_limit_profile CHECK (profile IN ('STUDENT', 'BUSINESS', 'OTHER')),
    CONSTRAINT ck_limit_profile_amounts CHECK (daily_limit_minor > 0 AND max_balance_minor > 0)
);

CREATE TABLE IF NOT EXISTS limit_requests (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    status character varying(10) DEFAULT 'OPEN' NOT NULL,
    message character varying(500),
    profile character varying(12),
    school_or_employer character varying(150),
    id_number_enc text,
    reason character varying(600),
    expected_monthly_minor bigint,
    requested_by uuid,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    submitted_at timestamp with time zone,
    decided_by uuid,
    decided_at timestamp with time zone,
    decision_note character varying(300),
    CONSTRAINT ck_limit_request_status CHECK (status IN ('OPEN', 'SUBMITTED', 'APPROVED', 'DECLINED', 'CANCELLED'))
);
-- one request at a time can be waiting for a customer or for an admin
CREATE UNIQUE INDEX IF NOT EXISTS uq_limit_request_active ON limit_requests (user_id) WHERE status IN ('OPEN', 'SUBMITTED');
CREATE INDEX IF NOT EXISTS idx_limit_requests_status ON limit_requests (status, submitted_at);

CREATE TABLE IF NOT EXISTS limit_request_files (
    id uuid PRIMARY KEY,
    request_id uuid NOT NULL REFERENCES limit_requests(id) ON DELETE CASCADE,
    name character varying(120) NOT NULL,
    content_type character varying(30) NOT NULL,
    size_bytes integer NOT NULL,
    data bytea NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_limit_request_files_req ON limit_request_files (request_id);
