-- Photos attached to support ticket messages (by the customer or by an admin).
CREATE TABLE support_ticket_files (
    id uuid PRIMARY KEY,
    message_id uuid NOT NULL REFERENCES support_ticket_messages(id) ON DELETE CASCADE,
    ticket_id uuid NOT NULL REFERENCES support_tickets(id) ON DELETE CASCADE,
    name varchar(80) NOT NULL,
    content_type varchar(20) NOT NULL,
    size_bytes integer NOT NULL,
    data bytea NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_support_ticket_files_message ON support_ticket_files (message_id);
CREATE INDEX idx_support_ticket_files_ticket ON support_ticket_files (ticket_id);
