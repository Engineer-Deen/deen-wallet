-- The attack section now shows only attackers. Remove what earlier versions stored about real customers:
-- the "looked like a bot but a real customer uses this address" notes, and wrong password / PIN / rate-limit records
-- from addresses a signed-in customer has used.
DELETE FROM security_events WHERE kind = 'AUTO_BAN_SKIPPED';
DELETE FROM security_events
 WHERE kind IN ('RATE_LIMIT', 'LOGIN_FAILED', 'PIN_FAILED', 'LOGIN_UNKNOWN', 'HUMAN_FAILED', 'REJECTED')
   AND ip IN (SELECT ip FROM known_client_ips);
