-- Delete messages in support tickets: "for me" (hidden per person) and "for everyone" (shown as deleted).
ALTER TABLE support_ticket_messages ADD COLUMN deleted_at timestamp with time zone;
ALTER TABLE support_ticket_messages ADD COLUMN deleted_by uuid;

CREATE TABLE support_message_hides (
    message_id uuid                     NOT NULL REFERENCES support_ticket_messages (id) ON DELETE CASCADE,
    user_id    uuid                     NOT NULL,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    PRIMARY KEY (message_id, user_id)
);
