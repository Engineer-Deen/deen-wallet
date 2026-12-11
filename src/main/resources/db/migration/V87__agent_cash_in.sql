-- Agent Cash In: an agent takes cash from a customer and the same amount (less the fee) is added to the customer's DeenWallet balance.
-- It reuses the transfers to customers. account says which payment account the money leaves from (MAIN as before, AGENTS for a cash in),
-- kind separates a cash in from an admin sending money, fee_value is what DeenWallet kept, commission_value is paid to the agent once the customer is credited.
ALTER TABLE wallet_customer_transfers
    ADD COLUMN account character varying(8) DEFAULT 'MAIN' NOT NULL,
    ADD COLUMN kind character varying(10) DEFAULT 'SEND' NOT NULL,
    ADD COLUMN fee_value bigint DEFAULT 0 NOT NULL,
    ADD COLUMN commission_value bigint DEFAULT 0 NOT NULL;
