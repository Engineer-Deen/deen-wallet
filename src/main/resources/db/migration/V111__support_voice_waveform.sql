-- The loudness bars of a voice note (a short list of numbers 0-99), so the chat can draw its waveform.
ALTER TABLE support_ticket_files ADD COLUMN IF NOT EXISTS waveform varchar(200);
