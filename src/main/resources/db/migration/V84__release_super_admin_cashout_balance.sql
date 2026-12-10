-- A super admin has no personal wallet to withdraw from. Cash out money that an earlier version credited to a super
-- admin's own wallet was therefore held back and could not be withdrawn. Release it so it is free in the main account.
UPDATE admin_wallets SET balance_value = 0, updated_at = now()
 WHERE balance_value > 0 AND user_id IN (SELECT id FROM users WHERE role = 'SUPER_ADMIN');
