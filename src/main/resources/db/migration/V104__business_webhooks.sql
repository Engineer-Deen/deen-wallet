-- Partner webhooks: where to send the "deposit paid" message, the secret that signs it, and the queue/log of messages.
ALTER TABLE business_accounts ADD COLUMN webhook_url varchar(300);
ALTER TABLE business_accounts ADD COLUMN webhook_secret varchar(80);

CREATE TABLE business_webhook_events (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    event_type varchar(30) NOT NULL,                         -- deposit.completed, webhook.test
    deposit_id uuid,
    payload text NOT NULL,
    status varchar(10) NOT NULL DEFAULT 'PENDING',           -- PENDING, DELIVERED, FAILED (gave up)
    attempts int NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    last_status int,
    last_error varchar(200),
    created_at timestamptz NOT NULL DEFAULT now(),
    delivered_at timestamptz
);
CREATE INDEX idx_business_webhook_due ON business_webhook_events (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX idx_business_webhook_user ON business_webhook_events (user_id, created_at DESC);
