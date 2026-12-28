CREATE TABLE business_ip_blocks (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    cidr varchar(64) NOT NULL,
    note varchar(60),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (user_id, cidr)
);
