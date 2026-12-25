-- Voice notes in support tickets: the length of a recording, in milliseconds (photos leave it empty).
ALTER TABLE support_ticket_files ADD COLUMN IF NOT EXISTS duration_ms integer;
