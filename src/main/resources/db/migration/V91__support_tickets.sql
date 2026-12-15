-- Support tickets: a customer writes to DeenWallet Transfer from the Support screen; admins answer from Admin Messaging.
-- status: OPEN (waiting for an admin), ANSWERED (an admin replied), CLOSED. user_unread / admin_unread mark what the other side has not read yet.
CREATE SEQUENCE support_ticket_seq START 1001;

CREATE TABLE support_tickets (
    id            uuid PRIMARY KEY,
    code          character varying(16)  NOT NULL UNIQUE,
    user_id       uuid                   NOT NULL,
    subject       character varying(120) NOT NULL,
    category      character varying(16)  NOT NULL DEFAULT 'GENERAL',
    reference     character varying(60),
    status        character varying(10)  NOT NULL DEFAULT 'OPEN',
    user_unread   boolean                NOT NULL DEFAULT FALSE,
    admin_unread  boolean                NOT NULL DEFAULT TRUE,
    created_at    timestamp with time zone NOT NULL DEFAULT now(),
    updated_at    timestamp with time zone NOT NULL DEFAULT now(),
    closed_at     timestamp with time zone
);
CREATE INDEX idx_support_tickets_user ON support_tickets (user_id, updated_at DESC);
CREATE INDEX idx_support_tickets_status ON support_tickets (status, updated_at DESC);

CREATE TABLE support_ticket_messages (
    id          uuid PRIMARY KEY,
    ticket_id   uuid                    NOT NULL REFERENCES support_tickets (id) ON DELETE CASCADE,
    sender_role character varying(8)    NOT NULL,
    sender_id   uuid                    NOT NULL,
    body        character varying(2000) NOT NULL,
    created_at  timestamp with time zone NOT NULL DEFAULT now()
);
CREATE INDEX idx_support_ticket_messages_ticket ON support_ticket_messages (ticket_id, created_at);
