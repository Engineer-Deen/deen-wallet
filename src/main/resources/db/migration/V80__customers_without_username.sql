-- Customers no longer have a username (only admins and super admins keep one).
DROP INDEX IF EXISTS uq_users_user_username;
ALTER TABLE users ALTER COLUMN username DROP NOT NULL;
UPDATE users SET username = NULL WHERE role = 'USER';
