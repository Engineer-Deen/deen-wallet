-- Cards linked by customers (only the provider's token and a masked number; the real card number never reaches DeenWallet).
CREATE TABLE linked_cards (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    card_token varchar(64) NOT NULL,
    masked varchar(32) NOT NULL,
    brand varchar(16) NOT NULL,
    expiry varchar(10),
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_linked_cards_token UNIQUE (user_id, card_token)
);
CREATE INDEX idx_linked_cards_user ON linked_cards (user_id);

-- One row per card payment (linking a card, or adding money from a saved card). Money is credited once, when the provider says it settled.
CREATE TABLE card_charges (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    purpose varchar(8) NOT NULL,
    order_number varchar(40) NOT NULL UNIQUE,
    usd_minor bigint NOT NULL,
    sle_minor bigint NOT NULL,
    card_id uuid,
    status varchar(10) NOT NULL DEFAULT 'PENDING',
    provider_payment_id varchar(64),
    note varchar(120),
    created_at timestamptz NOT NULL DEFAULT now(),
    settled_at timestamptz
);
CREATE INDEX idx_card_charges_user ON card_charges (user_id, created_at DESC);
