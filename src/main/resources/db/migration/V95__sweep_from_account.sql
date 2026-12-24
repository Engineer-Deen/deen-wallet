-- Money moved out of an account for earned shares: until now always out of the customers' wallet account. WAEC pins sold by agents are paid
-- from the agents account, so each move now says which account it leaves.
ALTER TABLE wallet_sweeps ADD COLUMN from_account varchar(8) NOT NULL DEFAULT 'WALLET';
ALTER TABLE wallet_sweeps ADD CONSTRAINT wallet_sweeps_from_account_check CHECK (from_account IN ('WALLET', 'AGENT'));
