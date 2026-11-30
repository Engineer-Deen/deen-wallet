-- DeenWallet Transfer - database schema (baseline).
--
-- This single script creates the complete database. It replaces the earlier step-by-step migrations V1 to V66.
-- A new database is built by this script alone. A database that already ran the old migrations is left
-- untouched, because Flyway sees version 67 as already applied.
-- Future changes go in new files V68, V69 and so on; never edit this file after it has been applied.
--
-- Amounts are whole numbers in minor units unless a column says otherwise (100 = SLE 1.00).

-- ----------------------------------------------------------------------
-- 1. Accounts and sign-in
-- ----------------------------------------------------------------------

-- Customers and admins share this table; the role column (USER, ADMIN, SUPER_ADMIN) tells them apart.
-- Phone, email, username and account number must each be unique within their group (customers vs admins).

CREATE TABLE users (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    full_name character varying(150) NOT NULL,
    username character varying(50) NOT NULL,
    phone character varying(20) NOT NULL,
    email character varying(150) NOT NULL,
    password_hash character varying(255) NOT NULL,
    account_number character varying(20) NOT NULL,
    email_verified boolean DEFAULT false NOT NULL,
    phone_verified boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    active boolean DEFAULT true NOT NULL,
    locked boolean DEFAULT false NOT NULL,
    pin_attempts integer DEFAULT 0 NOT NULL,
    locked_at timestamp with time zone,
    locked_by uuid,
    pin_hash character varying(255) NOT NULL,
    role character varying(50) DEFAULT 'USER'::character varying,
    verification_code character varying(10),
    -- failed password attempts since the last successful sign-in
    login_failed_attempts integer DEFAULT 0 NOT NULL,
    -- sign-in is blocked until this time after too many failed attempts
    login_locked_until timestamp with time zone,
    last_login_failed_at timestamp with time zone,
    -- admin must complete account recovery before using the admin app
    admin_recovery_required boolean DEFAULT false NOT NULL,
    -- the head of all admins; nobody else can control this account
    main_admin boolean DEFAULT false NOT NULL,
    -- comma-separated admin sections this admin may not open; empty means everything
    denied_sections character varying(300) DEFAULT ''::character varying NOT NULL,
    -- the admin who created this account
    created_by uuid,
    last_seen_at timestamp with time zone
)
WITH (fillfactor='85');

ALTER TABLE users
    ADD CONSTRAINT users_account_number_key UNIQUE (account_number);

ALTER TABLE users
    ADD CONSTRAINT users_pkey PRIMARY KEY (id);

CREATE INDEX idx_users_active ON users USING btree (active);

CREATE INDEX idx_users_admin_recovery ON users USING btree (admin_recovery_required) WHERE (admin_recovery_required = true);

CREATE INDEX idx_users_last_seen ON users USING btree (last_seen_at) WHERE (last_seen_at IS NOT NULL);

CREATE INDEX idx_users_locked ON users USING btree (locked);

CREATE INDEX idx_users_locked_at ON users USING btree (locked_at);

CREATE INDEX idx_users_login_locked_until ON users USING btree (login_locked_until);

CREATE INDEX idx_users_role_created_at ON users USING btree (role, created_at DESC);

CREATE INDEX idx_users_role_locked ON users USING btree (role, locked);

CREATE UNIQUE INDEX uq_users_admin_email ON users USING btree (email) WHERE (role IN ('ADMIN', 'SUPER_ADMIN'));

CREATE UNIQUE INDEX uq_users_admin_phone ON users USING btree (phone) WHERE (role IN ('ADMIN', 'SUPER_ADMIN'));

CREATE UNIQUE INDEX uq_users_admin_username ON users USING btree (username) WHERE (role IN ('ADMIN', 'SUPER_ADMIN'));

CREATE UNIQUE INDEX uq_users_user_email ON users USING btree (email) WHERE ((role)::text = 'USER'::text);

CREATE UNIQUE INDEX uq_users_user_phone ON users USING btree (phone) WHERE ((role)::text = 'USER'::text);

CREATE UNIQUE INDEX uq_users_user_username ON users USING btree (username) WHERE ((role)::text = 'USER'::text);

COMMENT ON COLUMN users.locked IS 'Account locked due to multiple failed PIN attempts';

COMMENT ON COLUMN users.pin_attempts IS 'Number of consecutive failed PIN attempts';

COMMENT ON COLUMN users.locked_at IS 'When the account was locked';

COMMENT ON COLUMN users.locked_by IS 'Admin who locked the account (NULL if auto-locked)';

COMMENT ON COLUMN users.pin_hash IS 'Hashed PIN for session security';

-- One-time codes sent by email for verification.

CREATE TABLE email_otps (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    email character varying(150) NOT NULL,
    code character varying(255) NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    used boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    attempts integer DEFAULT 0 NOT NULL
);

ALTER TABLE email_otps
    ADD CONSTRAINT email_otps_pkey PRIMARY KEY (id);

CREATE INDEX idx_email_otps_email_created_at ON email_otps USING btree (email, created_at DESC);

-- Login refresh tokens, so a session can be renewed and revoked. jti is the unique token id.

CREATE TABLE refresh_tokens (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    jti character varying(100) NOT NULL,
    user_id uuid NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    revoked boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    revoked_at timestamp with time zone,
    session_id uuid,
    device_key character varying(64),
    device_name character varying(120),
    device_platform character varying(30),
    last_ip character varying(64),
    last_used_at timestamp with time zone,
    first_login_at timestamp with time zone
);

ALTER TABLE refresh_tokens
    ADD CONSTRAINT refresh_tokens_jti_key UNIQUE (jti);

ALTER TABLE refresh_tokens
    ADD CONSTRAINT refresh_tokens_pkey PRIMARY KEY (id);

CREATE INDEX idx_refresh_tokens_expires_at ON refresh_tokens USING btree (expires_at);

CREATE INDEX idx_refresh_tokens_user_device ON refresh_tokens USING btree (user_id, device_key);

CREATE INDEX idx_refresh_tokens_user_id ON refresh_tokens USING btree (user_id);

CREATE INDEX idx_refresh_tokens_user_session ON refresh_tokens USING btree (user_id, session_id);

-- Password reset by email link. Only the hash of the token is stored; used_at marks a token as spent.

CREATE TABLE password_reset_tokens (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    user_id uuid NOT NULL,
    token_hash character varying(255) NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    used_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE password_reset_tokens
    ADD CONSTRAINT password_reset_tokens_pkey PRIMARY KEY (id);

ALTER TABLE password_reset_tokens
    ADD CONSTRAINT password_reset_tokens_token_hash_key UNIQUE (token_hash);

CREATE INDEX idx_password_reset_tokens_expires_at ON password_reset_tokens USING btree (expires_at);

CREATE INDEX idx_password_reset_tokens_user_id ON password_reset_tokens USING btree (user_id);

-- Forgotten-PIN flow for customers: the emailed code is verified first, then a one-time reset token is issued.
-- Only hashes are stored, never the code or the token.

CREATE TABLE pin_reset_challenges (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    email character varying(320) NOT NULL,
    otp_hash character varying(255) NOT NULL,
    otp_expires_at timestamp with time zone NOT NULL,
    otp_attempts integer DEFAULT 0 NOT NULL,
    otp_used boolean DEFAULT false NOT NULL,
    reset_token_hash character varying(255),
    reset_token_expires_at timestamp with time zone,
    reset_token_used_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL
);

ALTER TABLE pin_reset_challenges
    ADD CONSTRAINT pin_reset_challenges_pkey PRIMARY KEY (id);

CREATE INDEX idx_pin_reset_challenges_email_created ON pin_reset_challenges USING btree (email, created_at);

CREATE INDEX idx_pin_reset_challenges_token ON pin_reset_challenges USING btree (reset_token_hash);

-- Same flow as above for admins, kept in its own table keyed by the admin user id so the two never mix.

CREATE TABLE admin_pin_reset_challenges (
    id uuid NOT NULL,
    admin_id uuid NOT NULL,
    otp_hash character varying(100) NOT NULL,
    otp_expires_at timestamp with time zone NOT NULL,
    otp_attempts integer DEFAULT 0 NOT NULL,
    otp_used boolean DEFAULT false NOT NULL,
    reset_token_hash character varying(64),
    reset_token_expires_at timestamp with time zone,
    reset_token_used_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE admin_pin_reset_challenges
    ADD CONSTRAINT admin_pin_reset_challenges_pkey PRIMARY KEY (id);

CREATE INDEX idx_admin_pin_reset_admin ON admin_pin_reset_challenges USING btree (admin_id, created_at DESC);

CREATE UNIQUE INDEX uq_admin_pin_reset_token ON admin_pin_reset_challenges USING btree (reset_token_hash) WHERE (reset_token_hash IS NOT NULL);

-- Biometric login: the public keys registered by a customer's devices. Only the public key is stored.

CREATE TABLE biometric_credentials (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    user_id uuid NOT NULL,
    credential_id character varying(200) NOT NULL,
    public_key text NOT NULL,
    device_name character varying(150),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    last_used_at timestamp with time zone,
    revoked boolean DEFAULT false NOT NULL
);

ALTER TABLE biometric_credentials
    ADD CONSTRAINT biometric_credentials_credential_id_key UNIQUE (credential_id);

ALTER TABLE biometric_credentials
    ADD CONSTRAINT biometric_credentials_pkey PRIMARY KEY (id);

CREATE INDEX idx_biometric_credentials_credential_id ON biometric_credentials USING btree (credential_id);

CREATE INDEX idx_biometric_credentials_user_id ON biometric_credentials USING btree (user_id);

-- One-time challenge the server issues for each biometric sign-in or registration; marked used once consumed.

CREATE TABLE biometric_challenges (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    user_id uuid,
    credential_id character varying(200),
    challenge character varying(200) NOT NULL,
    purpose character varying(30) NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    used boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE biometric_challenges
    ADD CONSTRAINT biometric_challenges_challenge_key UNIQUE (challenge);

ALTER TABLE biometric_challenges
    ADD CONSTRAINT biometric_challenges_pkey PRIMARY KEY (id);

CREATE INDEX idx_biometric_challenges_challenge ON biometric_challenges USING btree (challenge);

CREATE INDEX idx_biometric_challenges_expires_at ON biometric_challenges USING btree (expires_at);

-- Recovery passcodes: an admin can keep up to 5 as a second way back in (besides the email code).

CREATE TABLE admin_passcodes (
    id uuid NOT NULL,
    admin_id uuid NOT NULL,
    label character varying(40) NOT NULL,
    passcode_hash character varying(100) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    last_used_at timestamp with time zone
);

ALTER TABLE admin_passcodes
    ADD CONSTRAINT admin_passcodes_pkey PRIMARY KEY (id);

CREATE INDEX idx_admin_passcodes_admin ON admin_passcodes USING btree (admin_id);

-- Passkeys (screen lock, fingerprint, face) an admin can use to verify their account. Only the public key is stored.

CREATE TABLE admin_passkeys (
    id uuid NOT NULL,
    admin_id uuid NOT NULL,
    label character varying(40) NOT NULL,
    credential_id character varying(1400) NOT NULL,
    public_key text NOT NULL,
    alg integer NOT NULL,
    sign_count bigint DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    last_used_at timestamp with time zone
);

ALTER TABLE admin_passkeys
    ADD CONSTRAINT admin_passkeys_credential_id_key UNIQUE (credential_id);

ALTER TABLE admin_passkeys
    ADD CONSTRAINT admin_passkeys_pkey PRIMARY KEY (id);

CREATE INDEX idx_admin_passkeys_admin ON admin_passkeys USING btree (admin_id);

-- Push notification (FCM) tokens of users' phones. A token belongs to one row only.

CREATE TABLE device_tokens (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    user_id uuid NOT NULL,
    fcm_token character varying(4096) NOT NULL,
    platform character varying(20) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE device_tokens
    ADD CONSTRAINT device_tokens_pkey PRIMARY KEY (id);

ALTER TABLE device_tokens
    ADD CONSTRAINT uq_device_tokens_fcm_token UNIQUE (fcm_token);

CREATE INDEX idx_device_tokens_user_id ON device_tokens USING btree (user_id);

-- Profile photo of a customer or admin: one small square JPEG per account.

CREATE TABLE user_photos (
    user_id uuid NOT NULL,
    content bytea NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE user_photos
    ADD CONSTRAINT user_photos_pkey PRIMARY KEY (user_id);

-- ----------------------------------------------------------------------
-- 2. Mobile money and bank transfers
-- ----------------------------------------------------------------------

-- Every money transfer. Amount columns ending in _value are in minor units (100 = SLE 1.00).
-- The monime_* columns hold the references returned by the payment provider, Monime.

CREATE TABLE transactions (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    user_id uuid NOT NULL,
    recipient_id uuid,
    amount_currency character varying(3) DEFAULT 'SLE'::character varying NOT NULL,
    -- transfer amount in minor units (100 = SLE 1.00)
    amount_value bigint NOT NULL,
    source_provider_id character varying(10) NOT NULL,
    source_phone character varying(20) NOT NULL,
    destination_provider_id character varying(10),
    destination_phone character varying(20),
    destination_holder_name character varying(150),
    monime_payment_code_id character varying(64),
    monime_ussd_code character varying(64),
    monime_payout_id character varying(64),
    status character varying(30) DEFAULT 'AWAITING_PAYMENT'::character varying NOT NULL,
    sms_sent boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    -- total fee in minor units
    fee_value bigint DEFAULT 0 NOT NULL,
    -- part of the fee: Monime charge for collecting the customer payment
    monime_deposit_fee_value bigint DEFAULT 0 NOT NULL,
    -- part of the fee: kept by DeenWallet Transfer
    deen_wallet_fee_value bigint DEFAULT 0 NOT NULL,
    -- part of the fee: Monime charge for sending the payout
    monime_withdrawal_fee_value bigint DEFAULT 0 NOT NULL,
    -- what the customer pays in total (amount plus fee), minor units
    total_charged_value bigint DEFAULT 0 NOT NULL,
    transaction_code character varying(50) NOT NULL,
    failure_reason character varying(1000),
    service_type character varying(30) DEFAULT 'MOBILE_MONEY'::character varying NOT NULL,
    destination_bank_provider_id character varying(64),
    destination_bank_name character varying(200),
    destination_bank_account_number character varying(64),
    destination_bank_holder_name character varying(200),
    destination_bank_kyc_verified boolean DEFAULT false NOT NULL,
    -- idempotency key sent by the app; the same key can never create a second transfer
    client_request_key character varying(64),
    -- when the customer payment was received
    paid_in_at timestamp with time zone,
    -- when the payout last failed (customer paid but the money was not sent)
    payout_failed_at timestamp with time zone,
    -- how many times the payout has been tried
    payout_attempt integer DEFAULT 0 NOT NULL,
    -- Monime id of the refund payout, when the customer was refunded
    refund_payout_id character varying(100),
    payment_request_id uuid,
    payer_name character varying(80),
    CONSTRAINT chk_transactions_status CHECK ((status IN ('AWAITING_PAYMENT', 'PAID_IN', 'PAYING_OUT', 'COMPLETED', 'FAILED', 'CANCELED', 'PAYOUT_FAILED', 'REFUND_PENDING', 'REFUNDED', 'NEEDS_REVIEW')))
);

ALTER TABLE transactions
    ADD CONSTRAINT transactions_pkey PRIMARY KEY (id);

ALTER TABLE transactions
    ADD CONSTRAINT uk_transaction_code UNIQUE (transaction_code);

CREATE INDEX idx_transactions_created_at ON transactions USING btree (created_at DESC);

CREATE INDEX idx_transactions_payment_code_id ON transactions USING btree (monime_payment_code_id);

CREATE INDEX idx_transactions_payment_request ON transactions USING btree (payment_request_id) WHERE (payment_request_id IS NOT NULL);

CREATE INDEX idx_transactions_payout_id ON transactions USING btree (monime_payout_id);

CREATE INDEX idx_transactions_recipient_id ON transactions USING btree (recipient_id) WHERE (recipient_id IS NOT NULL);

CREATE INDEX idx_transactions_service_type ON transactions USING btree (service_type);

CREATE INDEX idx_transactions_status_created ON transactions USING btree (status, created_at);

CREATE INDEX idx_transactions_status_created_at ON transactions USING btree (status, created_at);

CREATE INDEX idx_transactions_user_id_created_at ON transactions USING btree (user_id, created_at DESC);

CREATE INDEX idx_transactions_user_status ON transactions USING btree (user_id, status);

CREATE UNIQUE INDEX uq_transactions_monime_payment_code_id ON transactions USING btree (monime_payment_code_id) WHERE (monime_payment_code_id IS NOT NULL);

CREATE UNIQUE INDEX uq_transactions_monime_payout_id ON transactions USING btree (monime_payout_id) WHERE (monime_payout_id IS NOT NULL);

CREATE UNIQUE INDEX uq_transactions_payment_code_id ON transactions USING btree (monime_payment_code_id) WHERE (monime_payment_code_id IS NOT NULL);

CREATE UNIQUE INDEX uq_transactions_payout_id ON transactions USING btree (monime_payout_id) WHERE (monime_payout_id IS NOT NULL);

CREATE UNIQUE INDEX uq_transactions_refund_payout_id ON transactions USING btree (refund_payout_id) WHERE (refund_payout_id IS NOT NULL);

CREATE UNIQUE INDEX uq_transactions_user_client_request_key ON transactions USING btree (user_id, client_request_key) WHERE (client_request_key IS NOT NULL);

COMMENT ON COLUMN transactions.transaction_code IS 'Human-readable transaction ID (e.g., DW-20260905-A7B3C)';

-- Finished transactions moved out of the main table to keep it small. Same columns as transactions.

CREATE TABLE transactions_archive (
    id uuid NOT NULL,
    transaction_code character varying(64) NOT NULL,
    user_id uuid NOT NULL,
    recipient_id uuid,
    amount_currency character varying(10) NOT NULL,
    amount_value bigint NOT NULL,
    fee_value bigint NOT NULL,
    monime_deposit_fee_value bigint NOT NULL,
    deen_wallet_fee_value bigint NOT NULL,
    monime_withdrawal_fee_value bigint NOT NULL,
    total_charged_value bigint NOT NULL,
    source_provider_id character varying(20) NOT NULL,
    source_phone character varying(20) NOT NULL,
    destination_provider_id character varying(20),
    destination_phone character varying(20),
    destination_holder_name character varying(200),
    monime_payment_code_id character varying(100),
    monime_ussd_code character varying(50),
    monime_payout_id character varying(100),
    failure_reason character varying(1000),
    status character varying(30) NOT NULL,
    sms_sent boolean NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    archived_at timestamp with time zone DEFAULT now() NOT NULL,
    service_type character varying(30) DEFAULT 'MOBILE_MONEY'::character varying NOT NULL,
    destination_bank_provider_id character varying(64),
    destination_bank_name character varying(200),
    destination_bank_account_number character varying(64),
    destination_bank_holder_name character varying(200),
    destination_bank_kyc_verified boolean DEFAULT false NOT NULL
);

ALTER TABLE transactions_archive
    ADD CONSTRAINT transactions_archive_pkey PRIMARY KEY (id);

CREATE INDEX idx_tx_archive_code ON transactions_archive USING btree (transaction_code);

CREATE INDEX idx_tx_archive_user_id ON transactions_archive USING btree (user_id, created_at DESC);

-- Recipients a customer saved for repeat transfers. The same number and provider cannot be saved twice.

CREATE TABLE saved_recipients (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    user_id uuid NOT NULL,
    phone_number character varying(20),
    provider_id character varying(10),
    holder_name character varying(150),
    label character varying(50),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    recipient_type character varying(20) DEFAULT 'MOBILE_MONEY'::character varying NOT NULL,
    bank_provider_id character varying(64),
    bank_name character varying(200),
    bank_account_number character varying(64),
    bank_holder_name character varying(200),
    bank_kyc_verified boolean DEFAULT false NOT NULL,
    purpose character varying(20)
);

ALTER TABLE saved_recipients
    ADD CONSTRAINT saved_recipients_pkey PRIMARY KEY (id);

CREATE INDEX idx_saved_recipients_user_type ON saved_recipients USING btree (user_id, recipient_type);

CREATE UNIQUE INDEX uq_saved_bank_recipient ON saved_recipients USING btree (user_id, bank_provider_id, bank_account_number) WHERE ((recipient_type)::text = 'BANK'::text);

CREATE UNIQUE INDEX uq_saved_mobile_recipient ON saved_recipients USING btree (user_id, phone_number, provider_id, COALESCE(purpose, 'SEND'::character varying)) WHERE (phone_number IS NOT NULL);

-- In-app notifications shown to a customer. Deleted together with the user.

CREATE TABLE notifications (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    type character varying(40) NOT NULL,
    title character varying(200) NOT NULL,
    message character varying(2000) NOT NULL,
    transaction_id uuid,
    transaction_reference character varying(100),
    is_read boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE notifications
    ADD CONSTRAINT notifications_pkey PRIMARY KEY (id);

CREATE INDEX idx_notifications_user_created ON notifications USING btree (user_id, created_at DESC);

CREATE INDEX idx_notifications_user_unread ON notifications USING btree (user_id, is_read) WHERE (is_read = false);

-- Payment links a customer shares so anyone can pay them with mobile money.

CREATE TABLE payment_requests (
    id uuid NOT NULL,
    owner_user_id uuid NOT NULL,
    slug character varying(16) NOT NULL,
    title character varying(80) NOT NULL,
    note character varying(300),
    amount_value bigint,
    reusable boolean DEFAULT false NOT NULL,
    dest_type character varying(10) NOT NULL,
    dest_provider_id character varying(64) NOT NULL,
    dest_account character varying(64) NOT NULL,
    dest_holder_name character varying(200) NOT NULL,
    dest_bank_name character varying(200),
    status character varying(12) DEFAULT 'ACTIVE'::character varying NOT NULL,
    expires_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    closed_at timestamp with time zone,
    short_code character varying(6)
);

ALTER TABLE payment_requests
    ADD CONSTRAINT payment_requests_pkey PRIMARY KEY (id);

ALTER TABLE payment_requests
    ADD CONSTRAINT payment_requests_slug_key UNIQUE (slug);

CREATE INDEX idx_payment_requests_owner ON payment_requests USING btree (owner_user_id, created_at DESC);

CREATE UNIQUE INDEX ux_payment_requests_short_code ON payment_requests USING btree (short_code) WHERE (short_code IS NOT NULL);

-- Provider webhook events already handled. The unique event_key stops one event being processed twice.

CREATE TABLE webhook_events (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    event_key character varying(128) NOT NULL,
    event_name character varying(100) NOT NULL,
    resource_id character varying(128) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE webhook_events
    ADD CONSTRAINT webhook_events_event_key_key UNIQUE (event_key);

ALTER TABLE webhook_events
    ADD CONSTRAINT webhook_events_pkey PRIMARY KEY (id);

CREATE INDEX idx_webhook_events_created_at ON webhook_events USING btree (created_at);

-- Every recovery action on a failed payout: who did what, when, and with what result.

CREATE TABLE payout_recovery_actions (
    id uuid NOT NULL,
    transaction_id uuid NOT NULL,
    action character varying(30) NOT NULL,
    -- admin user id; NULL = system
    actor_id uuid,
    actor_email character varying(150),
    detail character varying(1000),
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE payout_recovery_actions
    ADD CONSTRAINT payout_recovery_actions_pkey PRIMARY KEY (id);

CREATE INDEX idx_pra_transaction ON payout_recovery_actions USING btree (transaction_id, created_at);

-- Which payment-service reference belongs to which payout, so the payouts list can show the DeenWallet reference.

CREATE TABLE wallet_payout_refs (
    payout_id text NOT NULL,
    txn_reference text,
    attempts integer DEFAULT 0 NOT NULL,
    last_try timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE wallet_payout_refs
    ADD CONSTRAINT wallet_payout_refs_pkey PRIMARY KEY (payout_id);

CREATE INDEX idx_wallet_payout_refs_ref ON wallet_payout_refs USING btree (txn_reference) WHERE (txn_reference IS NOT NULL);

-- ----------------------------------------------------------------------
-- 3. Identity verification (KYC)
-- ----------------------------------------------------------------------

-- One row per verification attempt: the details and the review result.

CREATE TABLE kyc_submissions (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    status character varying(12) DEFAULT 'DRAFT'::character varying NOT NULL,
    document_type character varying(20),
    full_name_on_document character varying(120),
    document_number_enc character varying(600),
    document_number_hash character varying(64),
    document_last4 character varying(4),
    date_of_birth date,
    document_expiry_date date,
    submitted_at timestamp with time zone,
    reviewed_at timestamp with time zone,
    reviewed_by uuid,
    reviewed_by_email character varying(254),
    rejection_reason character varying(500),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    nationality character varying(3),
    address_line character varying(120),
    city character varying(80),
    postal_code character varying(12),
    CONSTRAINT ck_kyc_document_type CHECK (((document_type IS NULL) OR (document_type IN ('NATIONAL_ID', 'DRIVERS_LICENSE', 'PASSPORT')))),
    CONSTRAINT ck_kyc_status CHECK ((status IN ('DRAFT', 'PENDING', 'APPROVED', 'REJECTED', 'REVOKED')))
);

ALTER TABLE kyc_submissions
    ADD CONSTRAINT kyc_submissions_pkey PRIMARY KEY (id);

CREATE INDEX idx_kyc_document_hash ON kyc_submissions USING btree (document_number_hash);

CREATE INDEX idx_kyc_status_submitted ON kyc_submissions USING btree (status, submitted_at);

CREATE INDEX idx_kyc_user_created ON kyc_submissions USING btree (user_id, created_at DESC);

CREATE UNIQUE INDEX uq_kyc_approved_document ON kyc_submissions USING btree (document_number_hash) WHERE (((status)::text = 'APPROVED'::text) AND (document_number_hash IS NOT NULL));

CREATE UNIQUE INDEX uq_kyc_one_approved_per_user ON kyc_submissions USING btree (user_id) WHERE ((status)::text = 'APPROVED'::text);

CREATE UNIQUE INDEX uq_kyc_one_open_per_user ON kyc_submissions USING btree (user_id) WHERE (status IN ('DRAFT', 'PENDING'));

-- The document photos, stored encrypted in this database.

CREATE TABLE kyc_documents (
    id uuid NOT NULL,
    submission_id uuid NOT NULL,
    kind character varying(8) NOT NULL,
    content_type character varying(20) NOT NULL,
    size_bytes integer NOT NULL,
    data bytea NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_kyc_document_kind CHECK ((kind IN ('FRONT', 'BACK', 'SELFIE')))
);

ALTER TABLE kyc_documents
    ADD CONSTRAINT kyc_documents_pkey PRIMARY KEY (id);

ALTER TABLE kyc_documents
    ADD CONSTRAINT uq_kyc_document_kind UNIQUE (submission_id, kind);

-- Who submitted, viewed, approved, rejected or revoked a verification, and when. Never updated.

CREATE TABLE kyc_audit (
    id uuid NOT NULL,
    submission_id uuid,
    user_id uuid NOT NULL,
    action character varying(30) NOT NULL,
    actor_id uuid,
    actor_email character varying(254),
    detail character varying(500),
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE kyc_audit
    ADD CONSTRAINT kyc_audit_pkey PRIMARY KEY (id);

CREATE INDEX idx_kyc_audit_submission ON kyc_audit USING btree (submission_id, created_at DESC);

CREATE INDEX idx_kyc_audit_user ON kyc_audit USING btree (user_id, created_at DESC);

-- ----------------------------------------------------------------------
-- 4. Customer DeenWallet balance
-- ----------------------------------------------------------------------

-- One row per customer: the DeenWallet balance in minor units (100 = SLE 1.00).

CREATE TABLE customer_wallets (
    user_id uuid NOT NULL,
    balance_minor bigint DEFAULT 0 NOT NULL,
    first_topup_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT customer_wallets_balance_minor_check CHECK ((balance_minor >= 0))
);

ALTER TABLE customer_wallets
    ADD CONSTRAINT customer_wallets_pkey PRIMARY KEY (user_id);

-- One row per balance movement (top-up, payment, refund). The history of customer_wallets.

CREATE TABLE customer_wallet_entries (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    -- type of movement
    kind character varying(20) NOT NULL,
    status character varying(20) NOT NULL,
    method character varying(10),
    amount_minor bigint NOT NULL,
    fee_minor bigint DEFAULT 0 NOT NULL,
    reference character varying(64) NOT NULL,
    checkout_session_id character varying(100),
    note character varying(200),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone,
    CONSTRAINT customer_wallet_entries_amount_minor_check CHECK ((amount_minor > 0))
);

ALTER TABLE customer_wallet_entries
    ADD CONSTRAINT customer_wallet_entries_pkey PRIMARY KEY (id);

CREATE INDEX idx_cwe_pending ON customer_wallet_entries USING btree (kind, status, created_at);

CREATE INDEX idx_cwe_user ON customer_wallet_entries USING btree (user_id, created_at DESC);

CREATE UNIQUE INDEX uq_cwe_reference ON customer_wallet_entries USING btree (reference);

CREATE UNIQUE INDEX uq_cwe_session ON customer_wallet_entries USING btree (checkout_session_id) WHERE (checkout_session_id IS NOT NULL);

-- Money moved out of the customers' wallet account (fees earned, WAEC pins, transfers abroad). The unique ref makes a repeated event harmless.

CREATE TABLE wallet_sweeps (
    id uuid NOT NULL,
    ref character varying(80) NOT NULL,
    to_account character varying(8) NOT NULL,
    amount_minor bigint NOT NULL,
    note character varying(200),
    status character varying(12) DEFAULT 'PENDING'::character varying NOT NULL,
    monime_transfer_id character varying(100),
    attempts integer DEFAULT 0 NOT NULL,
    failure_reason character varying(500),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone,
    CONSTRAINT wallet_sweeps_amount_minor_check CHECK ((amount_minor > 0)),
    CONSTRAINT wallet_sweeps_to_account_check CHECK ((to_account IN ('MAIN', 'WAEC')))
);

ALTER TABLE wallet_sweeps
    ADD CONSTRAINT wallet_sweeps_pkey PRIMARY KEY (id);

CREATE INDEX idx_wallet_sweeps_open ON wallet_sweeps USING btree (status, created_at);

CREATE UNIQUE INDEX uq_wallet_sweeps_ref ON wallet_sweeps USING btree (ref);

-- ----------------------------------------------------------------------
-- 5. Admin wallets and Monime accounts
-- ----------------------------------------------------------------------

-- Each admin's balance, a ledger inside the one Monime account. The Monime account holds the money; this only records who is owed what.

CREATE TABLE admin_wallets (
    user_id uuid NOT NULL,
    balance_value bigint DEFAULT 0 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT admin_wallets_balance_value_check CHECK ((balance_value >= 0))
);

ALTER TABLE admin_wallets
    ADD CONSTRAINT admin_wallets_pkey PRIMARY KEY (user_id);

-- One row per movement in an admin wallet (transfer in, withdrawal, reversal).

CREATE TABLE wallet_entries (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    kind character varying(24) NOT NULL,
    amount_value bigint NOT NULL,
    balance_after bigint NOT NULL,
    note character varying(300),
    counterparty_id uuid,
    counterparty_name character varying(150),
    withdrawal_id uuid,
    created_by uuid,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT wallet_entries_amount_value_check CHECK ((amount_value > 0))
);

ALTER TABLE wallet_entries
    ADD CONSTRAINT wallet_entries_pkey PRIMARY KEY (id);

CREATE INDEX idx_wallet_entries_created ON wallet_entries USING btree (created_at DESC);

CREATE INDEX idx_wallet_entries_user ON wallet_entries USING btree (user_id, created_at DESC);

-- Every withdrawal made from the admin Wallet screen.

CREATE TABLE wallet_withdrawals (
    id uuid NOT NULL,
    owner_user_id uuid NOT NULL,
    -- PLATFORM (super admin, from the Monime account) or ADMIN (from an admin wallet)
    scope character varying(10) NOT NULL,
    amount_value bigint NOT NULL,
    currency character varying(3) DEFAULT 'SLE'::character varying NOT NULL,
    -- momo or bank
    method character varying(8) NOT NULL,
    provider_id character varying(40) NOT NULL,
    destination character varying(40) NOT NULL,
    holder_name character varying(150),
    status character varying(12) DEFAULT 'PENDING'::character varying NOT NULL,
    monime_payout_id character varying(100),
    failure_reason character varying(500),
    attempts integer DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone,
    fee_value bigint DEFAULT 0 NOT NULL,
    account character varying(8) DEFAULT 'MAIN'::character varying NOT NULL,
    CONSTRAINT wallet_withdrawals_amount_value_check CHECK ((amount_value > 0))
);

ALTER TABLE wallet_withdrawals
    ADD CONSTRAINT wallet_withdrawals_pkey PRIMARY KEY (id);

CREATE INDEX idx_wallet_withdrawals_open ON wallet_withdrawals USING btree (status) WHERE (status IN ('PENDING', 'REVIEW'));

CREATE INDEX idx_wallet_withdrawals_owner ON wallet_withdrawals USING btree (owner_user_id, created_at DESC);

CREATE UNIQUE INDEX uq_wallet_withdrawals_payout ON wallet_withdrawals USING btree (monime_payout_id) WHERE (monime_payout_id IS NOT NULL);

-- Accounts an admin saved for withdrawals. Each admin sees only their own.

CREATE TABLE admin_saved_accounts (
    id uuid NOT NULL,
    owner_user_id uuid NOT NULL,
    method character varying(10) NOT NULL,
    provider_id character varying(60) NOT NULL,
    provider_name character varying(120) DEFAULT ''::character varying NOT NULL,
    destination character varying(40) NOT NULL,
    holder_name character varying(200) DEFAULT ''::character varying NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE admin_saved_accounts
    ADD CONSTRAINT admin_saved_accounts_pkey PRIMARY KEY (id);

ALTER TABLE admin_saved_accounts
    ADD CONSTRAINT uq_admin_saved_account UNIQUE (owner_user_id, method, provider_id, destination);

CREATE INDEX idx_admin_saved_owner ON admin_saved_accounts USING btree (owner_user_id, created_at DESC);

-- One row per transfer between the two Monime accounts. amount_value is in minor units.

CREATE TABLE wallet_account_transfers (
    id uuid NOT NULL,
    -- MAIN or WAEC
    from_account character varying(8) NOT NULL,
    to_account character varying(8) NOT NULL,
    amount_value bigint NOT NULL,
    currency character varying(3) DEFAULT 'SLE'::character varying NOT NULL,
    status character varying(12) DEFAULT 'PENDING'::character varying NOT NULL,
    monime_transfer_id character varying(100),
    failure_reason character varying(500),
    attempts integer DEFAULT 0 NOT NULL,
    created_by uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone,
    CONSTRAINT wallet_account_transfers_amount_value_check CHECK ((amount_value > 0))
);

ALTER TABLE wallet_account_transfers
    ADD CONSTRAINT wallet_account_transfers_pkey PRIMARY KEY (id);

CREATE INDEX idx_wallet_account_transfers_created ON wallet_account_transfers USING btree (created_at DESC);

CREATE INDEX idx_wallet_account_transfers_open ON wallet_account_transfers USING btree (status) WHERE (status IN ('PENDING', 'REVIEW'));

-- ----------------------------------------------------------------------
-- 6. WAEC result pins
-- ----------------------------------------------------------------------

-- Stock of WAEC result pins, stored encrypted. Status moves AVAILABLE, RESERVED, SOLD.

CREATE TABLE waec_pins (
    id uuid NOT NULL,
    pin_encrypted character varying(600) NOT NULL,
    serial_encrypted character varying(600) NOT NULL,
    pin_hash character varying(64) NOT NULL,
    serial_hash character varying(64) NOT NULL,
    pin_last4 character varying(4) NOT NULL,
    serial_last4 character varying(4) NOT NULL,
    status character varying(12) DEFAULT 'AVAILABLE'::character varying NOT NULL,
    order_id uuid,
    reserved_at timestamp with time zone,
    sold_at timestamp with time zone,
    added_by uuid,
    added_by_email character varying(254),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_waec_pins_status CHECK ((status IN ('AVAILABLE', 'RESERVED', 'SOLD')))
);

ALTER TABLE waec_pins
    ADD CONSTRAINT uq_waec_pins_pin_hash UNIQUE (pin_hash);

ALTER TABLE waec_pins
    ADD CONSTRAINT uq_waec_pins_serial_hash UNIQUE (serial_hash);

ALTER TABLE waec_pins
    ADD CONSTRAINT waec_pins_pkey PRIMARY KEY (id);

CREATE INDEX idx_waec_pins_available ON waec_pins USING btree (created_at, id) WHERE ((status)::text = 'AVAILABLE'::text);

CREATE INDEX idx_waec_pins_order ON waec_pins USING btree (order_id);

CREATE INDEX idx_waec_pins_status ON waec_pins USING btree (status);

-- One order per purchase. Delivery is by email or phone and is retried on failure.

CREATE TABLE waec_orders (
    id uuid NOT NULL,
    transaction_id uuid NOT NULL,
    transaction_code character varying(60) NOT NULL,
    user_id uuid NOT NULL,
    quantity integer NOT NULL,
    unit_price_value bigint NOT NULL,
    amount_value bigint NOT NULL,
    fee_value bigint NOT NULL,
    total_charged_value bigint NOT NULL,
    delivery_channel character varying(10) DEFAULT 'EMAIL'::character varying NOT NULL,
    delivery_email character varying(254),
    delivery_phone character varying(32),
    delivery_status character varying(12) DEFAULT 'PENDING'::character varying NOT NULL,
    delivery_attempts integer DEFAULT 0 NOT NULL,
    last_delivery_error character varying(500),
    fulfilled_at timestamp with time zone,
    delivered_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_waec_orders_delivery_status CHECK ((delivery_status IN ('PENDING', 'SENT', 'FAILED')))
);

ALTER TABLE waec_orders
    ADD CONSTRAINT uq_waec_orders_transaction UNIQUE (transaction_id);

ALTER TABLE waec_orders
    ADD CONSTRAINT waec_orders_pkey PRIMARY KEY (id);

CREATE INDEX idx_waec_orders_code ON waec_orders USING btree (transaction_code);

CREATE INDEX idx_waec_orders_email ON waec_orders USING btree (delivery_email);

CREATE INDEX idx_waec_orders_fulfilled ON waec_orders USING btree (fulfilled_at DESC);

CREATE INDEX idx_waec_orders_user ON waec_orders USING btree (user_id);

-- Who revealed, resent or added pins (admin accountability).

CREATE TABLE waec_audit (
    id uuid NOT NULL,
    order_id uuid,
    action character varying(30) NOT NULL,
    actor_id uuid,
    actor_email character varying(254),
    detail character varying(500),
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE waec_audit
    ADD CONSTRAINT waec_audit_pkey PRIMARY KEY (id);

CREATE INDEX idx_waec_audit_order ON waec_audit USING btree (order_id, created_at DESC);

-- ----------------------------------------------------------------------
-- 7. Send Abroad (pawaPay)
-- ----------------------------------------------------------------------

CREATE SEQUENCE cross_border_corridors_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

-- Price list the admin controls: rate and fees per country and mobile money provider.

CREATE TABLE cross_border_corridors (
    id bigint NOT NULL,
    -- destination, ISO3 (GHA)
    country character varying(3) NOT NULL,
    country_name character varying(60) NOT NULL,
    -- 233
    dial_code character varying(5) NOT NULL,
    -- pawaPay provider code, e.g. MTN_MOMO_GHA
    provider character varying(40) NOT NULL,
    provider_name character varying(60) NOT NULL,
    -- the recipient's currency
    currency character varying(3) NOT NULL,
    receive_decimals integer DEFAULT 2 NOT NULL,
    -- 1 SLE = rate units of the recipient's currency
    rate numeric(24,8) DEFAULT 0 NOT NULL,
    fee_percent numeric(6,3) DEFAULT 0 NOT NULL,
    fee_flat numeric(20,2) DEFAULT 0 NOT NULL,
    min_send numeric(20,2) DEFAULT 10 NOT NULL,
    max_send numeric(20,2) DEFAULT 5000 NOT NULL,
    enabled boolean DEFAULT false NOT NULL,
    sort_order integer DEFAULT 0 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_by character varying(254)
);

ALTER TABLE cross_border_corridors
    ADD CONSTRAINT cross_border_corridors_pkey PRIMARY KEY (id);

ALTER TABLE cross_border_corridors
    ADD CONSTRAINT uq_cbc_country_provider UNIQUE (country, provider);

ALTER SEQUENCE cross_border_corridors_id_seq OWNED BY cross_border_corridors.id;

ALTER TABLE cross_border_corridors ALTER COLUMN id SET DEFAULT nextval('cross_border_corridors_id_seq'::regclass);

-- Sender details saved for next time, stored encrypted in data_enc.

CREATE TABLE cross_border_sender_profiles (
    user_id uuid NOT NULL,
    data_enc text NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE cross_border_sender_profiles
    ADD CONSTRAINT cross_border_sender_profiles_pkey PRIMARY KEY (user_id);

-- Recipients a customer has sent money abroad to. One row per customer, provider and number.

CREATE TABLE cross_border_recipients (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    country character varying(3) NOT NULL,
    provider character varying(40) NOT NULL,
    phone character varying(20) NOT NULL,
    first_name character varying(64) NOT NULL,
    last_name character varying(64) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE cross_border_recipients
    ADD CONSTRAINT cross_border_recipients_pkey PRIMARY KEY (id);

ALTER TABLE cross_border_recipients
    ADD CONSTRAINT uq_cbr_user_provider_phone UNIQUE (user_id, provider, phone);

CREATE INDEX idx_cbr_user ON cross_border_recipients USING btree (user_id);

-- Transfers from Sierra Leone to a mobile money wallet in another country.

CREATE TABLE cross_border_transfers (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    status character varying(16) NOT NULL,
    -- what the sender pays (collected from the sender's mobile money)
    send_amount numeric(20,2) NOT NULL,
    send_currency character varying(3) NOT NULL,
    fee_amount numeric(20,2) DEFAULT 0 NOT NULL,
    -- what the recipient receives
    receive_amount numeric(20,3) NOT NULL,
    receive_currency character varying(3) NOT NULL,
    fx_rate numeric(24,8) NOT NULL,
    -- e.g. ORANGE_SLE
    payer_provider character varying(40) NOT NULL,
    payer_phone character varying(20) NOT NULL,
    dest_country character varying(3) NOT NULL,
    -- e.g. MTN_MOMO_UGA
    dest_provider character varying(40) NOT NULL,
    recipient_phone character varying(20) NOT NULL,
    recipient_first_name character varying(64) NOT NULL,
    recipient_last_name character varying(64) NOT NULL,
    -- ids are created and saved BEFORE any call, so a retry can never charge or pay twice
    deposit_id uuid NOT NULL,
    remittance_id uuid NOT NULL,
    refund_id uuid NOT NULL,
    deposit_status character varying(24),
    remittance_status character varying(24),
    refund_status character varying(24),
    deposit_provider_txn_id character varying(100),
    remittance_provider_txn_id character varying(100),
    -- sender KYC details (ID number etc.), encrypted
    sender_enc text NOT NULL,
    failure_code character varying(64),
    failure_message character varying(500),
    attempts integer DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone,
    client_request_id uuid,
    CONSTRAINT cross_border_transfers_receive_amount_check CHECK ((receive_amount > (0)::numeric)),
    CONSTRAINT cross_border_transfers_send_amount_check CHECK ((send_amount > (0)::numeric))
);

ALTER TABLE cross_border_transfers
    ADD CONSTRAINT cross_border_transfers_deposit_id_key UNIQUE (deposit_id);

ALTER TABLE cross_border_transfers
    ADD CONSTRAINT cross_border_transfers_pkey PRIMARY KEY (id);

ALTER TABLE cross_border_transfers
    ADD CONSTRAINT cross_border_transfers_refund_id_key UNIQUE (refund_id);

ALTER TABLE cross_border_transfers
    ADD CONSTRAINT cross_border_transfers_remittance_id_key UNIQUE (remittance_id);

CREATE INDEX idx_cbt_open ON cross_border_transfers USING btree (updated_at) WHERE (status IN ('CREATED', 'COLLECTING', 'COLLECTED', 'REMITTING', 'REFUNDING'));

CREATE INDEX idx_cbt_user_created ON cross_border_transfers USING btree (user_id, created_at DESC);

CREATE UNIQUE INDEX uq_cbt_client_request ON cross_border_transfers USING btree (user_id, client_request_id) WHERE (client_request_id IS NOT NULL);

-- pawaPay callbacks already handled, so a repeated callback is ignored.

CREATE TABLE pawapay_events (
    id uuid NOT NULL,
    event_key character varying(128) NOT NULL,
    -- deposits, remittances, refunds, payouts
    kind character varying(16) NOT NULL,
    resource_id character varying(64) NOT NULL,
    -- the status the callback claimed (never trusted; the status is re-read from pawaPay)
    claimed character varying(24),
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE pawapay_events
    ADD CONSTRAINT pawapay_events_event_key_key UNIQUE (event_key);

ALTER TABLE pawapay_events
    ADD CONSTRAINT pawapay_events_pkey PRIMARY KEY (id);

CREATE INDEX idx_pawapay_events_resource ON pawapay_events USING btree (resource_id);

-- ----------------------------------------------------------------------
-- 8. Crypto
-- ----------------------------------------------------------------------

-- Send to a crypto wallet: the customer pays with mobile money and the provider sends USDT to their wallet.
-- DeenWallet never holds the money or the crypto, so there is no balance table.

CREATE TABLE crypto_orders (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    reference character varying(24) NOT NULL,
    amount_minor bigint NOT NULL,
    operator character varying(12) NOT NULL,
    phone character varying(20) NOT NULL,
    asset character varying(8) NOT NULL,
    chain character varying(12) NOT NULL,
    address character varying(120) NOT NULL,
    provider_tx_id character varying(100),
    status character varying(12) DEFAULT 'CREATED'::character varying NOT NULL,
    crypto_amount character varying(40),
    chain_tx_id character varying(140),
    failure_reason character varying(300),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone
);

ALTER TABLE crypto_orders
    ADD CONSTRAINT crypto_orders_pkey PRIMARY KEY (id);

ALTER TABLE crypto_orders
    ADD CONSTRAINT crypto_orders_reference_key UNIQUE (reference);

CREATE INDEX idx_crypto_orders_open ON crypto_orders USING btree (status, created_at) WHERE (status IN ('CREATED', 'PENDING'));

CREATE INDEX idx_crypto_orders_provider ON crypto_orders USING btree (provider_tx_id) WHERE (provider_tx_id IS NOT NULL);

CREATE INDEX idx_crypto_orders_user ON crypto_orders USING btree (user_id, created_at DESC);

-- ----------------------------------------------------------------------
-- 9. Support mailbox
-- ----------------------------------------------------------------------

-- Customer emails read from the support inbox (IMAP) and the replies sent.

CREATE TABLE mail_messages (
    id uuid NOT NULL,
    thread_id uuid NOT NULL,
    -- IN (from a customer) or OUT (sent by an admin)
    direction character varying(3) NOT NULL,
    -- the email's own Message-ID (IN only); unique so nothing is stored twice
    rfc_message_id character varying(300),
    imap_uid bigint,
    -- the customer: sender of IN, recipient of OUT
    counterparty_email character varying(254) NOT NULL,
    counterparty_name character varying(200) DEFAULT ''::character varying NOT NULL,
    subject character varying(300) DEFAULT ''::character varying NOT NULL,
    body_text text DEFAULT ''::text NOT NULL,
    attachments integer DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    is_read boolean DEFAULT false NOT NULL,
    sent_by_id uuid,
    sent_by_name character varying(200) DEFAULT ''::character varying NOT NULL,
    provider_message_id character varying(80),
    status character varying(12) DEFAULT 'RECEIVED'::character varying NOT NULL,
    error character varying(300) DEFAULT ''::character varying NOT NULL,
    request_id uuid
);

ALTER TABLE mail_messages
    ADD CONSTRAINT mail_messages_pkey PRIMARY KEY (id);

ALTER TABLE mail_messages
    ADD CONSTRAINT uq_mail_rfc_message_id UNIQUE (rfc_message_id);

CREATE INDEX idx_mail_created ON mail_messages USING btree (created_at DESC);

CREATE INDEX idx_mail_thread ON mail_messages USING btree (thread_id, created_at);

CREATE INDEX idx_mail_unread ON mail_messages USING btree (direction, is_read) WHERE (((direction)::text = 'IN'::text) AND (is_read = false));

CREATE UNIQUE INDEX uq_mail_request_id ON mail_messages USING btree (request_id);

-- Single row (id 1): state of the inbox reader - last UID read and last error.

CREATE TABLE mail_state (
    id integer NOT NULL,
    imap_validity bigint DEFAULT 0 NOT NULL,
    last_uid bigint DEFAULT 0 NOT NULL,
    last_poll timestamp with time zone,
    last_error character varying(300) DEFAULT ''::character varying NOT NULL,
    fail_count integer DEFAULT 0 NOT NULL
);

ALTER TABLE mail_state
    ADD CONSTRAINT mail_state_pkey PRIMARY KEY (id);

-- ----------------------------------------------------------------------
-- 10. Admin tools, security and monitoring
-- ----------------------------------------------------------------------

-- One line per thing an admin did: who, what, on whom, when, from where.

CREATE TABLE admin_audit (
    id uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    category character varying(20) NOT NULL,
    action character varying(40) NOT NULL,
    summary character varying(200) NOT NULL,
    actor_id uuid,
    actor_name character varying(200),
    actor_email character varying(254),
    target_id uuid,
    target_name character varying(200),
    detail character varying(500),
    ip character varying(64),
    status_code integer
);

ALTER TABLE admin_audit
    ADD CONSTRAINT admin_audit_pkey PRIMARY KEY (id);

CREATE INDEX idx_admin_audit_actor ON admin_audit USING btree (actor_id, created_at DESC);

CREATE INDEX idx_admin_audit_category ON admin_audit USING btree (category, created_at DESC);

CREATE INDEX idx_admin_audit_created ON admin_audit USING btree (created_at DESC);

-- Small key/value settings an admin can change from the admin app.

CREATE TABLE app_settings (
    setting_key character varying(60) NOT NULL,
    setting_value character varying(500) NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE app_settings
    ADD CONSTRAINT app_settings_pkey PRIMARY KEY (setting_key);

-- Single row: the emergency freeze switch for all money movement.

CREATE TABLE money_safety (
    id smallint NOT NULL,
    frozen boolean DEFAULT false NOT NULL,
    reason character varying(300),
    changed_by uuid,
    changed_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE money_safety
    ADD CONSTRAINT money_safety_pkey PRIMARY KEY (id);

-- One row per day with totals only (count, volume, fees). Keeps business history after old transactions are deleted.

CREATE TABLE daily_stats (
    day date NOT NULL,
    tx_count bigint DEFAULT 0 NOT NULL,
    volume_value bigint DEFAULT 0 NOT NULL,
    fees_value bigint DEFAULT 0 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE daily_stats
    ADD CONSTRAINT daily_stats_pkey PRIMARY KEY (day);

-- Month-by-month usage of this server, to compare with the hosting bill.

CREATE TABLE usage_monthly (
    -- e.g. 2026-10
    month character(7) NOT NULL,
    -- data sent out to the internet
    tx_bytes bigint DEFAULT 0 NOT NULL,
    -- data received
    rx_bytes bigint DEFAULT 0 NOT NULL,
    -- highest storage used this month
    disk_used bigint DEFAULT 0 NOT NULL,
    disk_total bigint DEFAULT 0 NOT NULL,
    ram_peak_pct numeric(5,1) DEFAULT 0 NOT NULL,
    cpu_peak_pct numeric(5,1) DEFAULT 0 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE usage_monthly
    ADD CONSTRAINT usage_monthly_pkey PRIMARY KEY (month);

-- Error reports sent by the apps. Rows older than 30 days are deleted by a scheduled job.

CREATE TABLE error_logs (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    user_id uuid,
    error_type character varying(30) NOT NULL,
    message character varying(2000),
    status_code integer,
    url character varying(500),
    user_agent character varying(500),
    action_buffer character varying(4000),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    stack text,
    line integer,
    col integer,
    source_app character varying(10) DEFAULT 'user'::character varying NOT NULL,
    endpoint_path character varying(300),
    http_method character varying(10)
);

ALTER TABLE error_logs
    ADD CONSTRAINT error_logs_pkey PRIMARY KEY (id);

CREATE INDEX idx_error_logs_created_at ON error_logs USING btree (created_at);

CREATE INDEX idx_error_logs_created_at_source ON error_logs USING btree (created_at DESC, source_app);

CREATE INDEX idx_error_logs_error_type ON error_logs USING btree (error_type);

CREATE INDEX idx_error_logs_user_id ON error_logs USING btree (user_id);

CREATE SEQUENCE security_events_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

-- Things a security person should look at: rate-limit blocks, failed logins, scanners.

CREATE TABLE security_events (
    id bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    ip character varying(64) NOT NULL,
    kind character varying(20) NOT NULL,
    method character varying(10),
    path character varying(200),
    status integer,
    user_agent character varying(160),
    detail character varying(120)
);

ALTER TABLE security_events
    ADD CONSTRAINT security_events_pkey PRIMARY KEY (id);

CREATE INDEX idx_security_events_ip ON security_events USING btree (ip, created_at DESC);

CREATE INDEX idx_security_events_time ON security_events USING btree (created_at DESC);

ALTER SEQUENCE security_events_id_seq OWNED BY security_events.id;

ALTER TABLE security_events ALTER COLUMN id SET DEFAULT nextval('security_events_id_seq'::regclass);

-- Addresses an admin blocked. expires_at empty means blocked until unblocked.

CREATE TABLE blocked_ips (
    ip character varying(64) NOT NULL,
    reason character varying(200),
    blocked_by character varying(150),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    expires_at timestamp with time zone
);

ALTER TABLE blocked_ips
    ADD CONSTRAINT blocked_ips_pkey PRIMARY KEY (ip);

-- Addresses hidden from the Server Metrics attack lists. Not the same as blocked.

CREATE TABLE dismissed_ips (
    ip character varying(64) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE dismissed_ips
    ADD CONSTRAINT dismissed_ips_pkey PRIMARY KEY (ip);

-- Addresses real signed-in users used recently. The automatic ban never blocks these. Rows older than 60 days are deleted nightly.

CREATE TABLE known_client_ips (
    ip character varying(64) NOT NULL,
    last_seen timestamp with time zone DEFAULT now() NOT NULL
);

ALTER TABLE known_client_ips
    ADD CONSTRAINT known_client_ips_pkey PRIMARY KEY (ip);

CREATE INDEX idx_known_client_ips_last_seen ON known_client_ips USING btree (last_seen);

-- ----------------------------------------------------------------------
-- Links between tables (foreign keys)
-- ----------------------------------------------------------------------

ALTER TABLE biometric_challenges
    ADD CONSTRAINT biometric_challenges_user_id_fkey FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;

ALTER TABLE biometric_credentials
    ADD CONSTRAINT biometric_credentials_user_id_fkey FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;

ALTER TABLE device_tokens
    ADD CONSTRAINT device_tokens_user_id_fkey FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;

ALTER TABLE pin_reset_challenges
    ADD CONSTRAINT fk_pin_reset_challenges_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;

ALTER TABLE kyc_documents
    ADD CONSTRAINT kyc_documents_submission_id_fkey FOREIGN KEY (submission_id) REFERENCES kyc_submissions(id) ON DELETE CASCADE;

ALTER TABLE notifications
    ADD CONSTRAINT notifications_user_id_fkey FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;

ALTER TABLE password_reset_tokens
    ADD CONSTRAINT password_reset_tokens_user_id_fkey FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;

ALTER TABLE payout_recovery_actions
    ADD CONSTRAINT payout_recovery_actions_transaction_id_fkey FOREIGN KEY (transaction_id) REFERENCES transactions(id);

ALTER TABLE refresh_tokens
    ADD CONSTRAINT refresh_tokens_user_id_fkey FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;

ALTER TABLE saved_recipients
    ADD CONSTRAINT saved_recipients_user_id_fkey FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;

ALTER TABLE transactions
    ADD CONSTRAINT transactions_recipient_id_fkey FOREIGN KEY (recipient_id) REFERENCES saved_recipients(id);

ALTER TABLE transactions
    ADD CONSTRAINT transactions_user_id_fkey FOREIGN KEY (user_id) REFERENCES users(id);

-- ----------------------------------------------------------------------
-- Starting rows
-- ----------------------------------------------------------------------

-- The inbox reader and the emergency freeze each use one fixed row.
INSERT INTO mail_state VALUES (1, 0, 0, NULL, '', 0);
INSERT INTO money_safety VALUES (1, false, NULL, NULL, '2026-11-26 21:47:40.714051+00');
