-- DeenWallet Agents: people who pay cash outs and register on the Agents site. They are rows of "users" with role AGENT.
-- An agent may share an email address or phone number with a customer, but not with another agent.
CREATE UNIQUE INDEX IF NOT EXISTS uq_users_agent_email ON users USING btree (email) WHERE ((role)::text = 'AGENT'::text);
CREATE UNIQUE INDEX IF NOT EXISTS uq_users_agent_phone ON users USING btree (phone) WHERE ((role)::text = 'AGENT'::text);

CREATE TABLE IF NOT EXISTS agent_profiles (
    user_id uuid PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    status character varying(12) DEFAULT 'PENDING' NOT NULL,
    shop_name character varying(120) NOT NULL,
    address character varying(250) NOT NULL,
    city character varying(80) NOT NULL,
    id_type character varying(20) NOT NULL,
    id_number_enc text NOT NULL,
    id_number_hash character varying(64) NOT NULL,
    reject_reason character varying(300),
    reviewed_by uuid,
    reviewed_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_agent_status CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'SUSPENDED')),
    CONSTRAINT ck_agent_id_type CHECK (id_type IN ('NATIONAL_ID', 'DRIVERS_LICENCE', 'PASSPORT', 'VOTER_ID'))
);

-- The same identity document cannot be used by two live agent applications.
CREATE UNIQUE INDEX IF NOT EXISTS uq_agent_profiles_idhash ON agent_profiles USING btree (id_number_hash) WHERE (status IN ('PENDING', 'APPROVED', 'SUSPENDED'));
CREATE INDEX IF NOT EXISTS idx_agent_profiles_status_created ON agent_profiles USING btree (status, created_at DESC);

-- The ID card photos and the selfie. data is AES-GCM ciphertext (the same protection as the customer ID verification photos).
CREATE TABLE IF NOT EXISTS agent_documents (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    kind character varying(8) NOT NULL,
    content_type character varying(20) NOT NULL,
    size_bytes integer NOT NULL,
    data bytea NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_agent_doc_kind CHECK (kind IN ('FRONT', 'BACK', 'SELFIE')),
    CONSTRAINT uq_agent_doc_kind UNIQUE (user_id, kind)
);
