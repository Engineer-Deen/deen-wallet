-- A business "Get paid" link is one reusable payment page. Each payment made on it gets its own one-time page and deposit, linked back here.
ALTER TABLE payment_requests ADD COLUMN parent_id uuid;
CREATE INDEX idx_payment_requests_parent ON payment_requests (parent_id) WHERE parent_id IS NOT NULL;
