-- Agent code: a random 6-character code (six digits, or three letters and three digits mixed) for every agent.
ALTER TABLE agent_profiles ADD COLUMN IF NOT EXISTS agent_code character varying(6);
CREATE UNIQUE INDEX IF NOT EXISTS uq_agent_profiles_code ON agent_profiles (agent_code) WHERE agent_code IS NOT NULL;

-- Transaction History is read-only and opt-in: existing admins start without it until a super admin switches it on.
UPDATE users
   SET denied_sections = CASE WHEN denied_sections IS NULL OR denied_sections = '' THEN 'transactions' ELSE denied_sections || ',transactions' END
 WHERE role = 'ADMIN' AND (',' || COALESCE(denied_sections, '') || ',') NOT LIKE '%,transactions,%';
