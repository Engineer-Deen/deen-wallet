-- The account type of an agent's business account (BUSINESS, STUDENT, OTHER).
ALTER TABLE business_accounts ADD COLUMN IF NOT EXISTS account_type character varying(10) NOT NULL DEFAULT 'BUSINESS';
-- Requests are now of two kinds: ID (a verified customer sends a new ID) and DETAILS (an agent sends more details).
ALTER TABLE limit_requests ADD COLUMN IF NOT EXISTS kind character varying(8) NOT NULL DEFAULT 'DETAILS';
-- Customers no longer have their own limits: drop those and close what was waiting from the first version.
DROP TABLE IF EXISTS limit_profiles;
UPDATE limit_requests SET status = 'CANCELLED', decided_at = now() WHERE status IN ('OPEN', 'SUBMITTED');
