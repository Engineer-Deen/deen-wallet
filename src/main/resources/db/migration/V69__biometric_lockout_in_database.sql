-- The biometric sign-in lockout (5 wrong proofs in 10 minutes blocks that phone for 10 minutes)
-- is now kept on the credential row, so a server restart does not reset it.
ALTER TABLE biometric_credentials
    ADD COLUMN failed_attempts integer NOT NULL DEFAULT 0,
    ADD COLUMN first_failed_at timestamp with time zone,
    ADD COLUMN blocked_until timestamp with time zone;
