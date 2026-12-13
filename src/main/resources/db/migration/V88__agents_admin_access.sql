-- Agents became a section a super admin can switch on or off for an admin. Until now only super admins could open it,
-- so every existing admin starts with Agents switched off (a super admin can switch it on in Admin Management).
UPDATE users
SET denied_sections = CASE WHEN denied_sections IS NULL OR denied_sections = '' THEN 'agents' ELSE denied_sections || ',agents' END
WHERE role = 'ADMIN'
  AND (',' || COALESCE(denied_sections, '') || ',') NOT LIKE '%,agents,%';
