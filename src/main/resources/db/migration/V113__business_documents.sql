-- Business certificates and other business papers added to a Developer application. data is AES-GCM ciphertext (same protection as the ID photos).
CREATE TABLE IF NOT EXISTS business_documents (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name character varying(120) NOT NULL,
    content_type character varying(30) NOT NULL,
    size_bytes integer NOT NULL,
    data bytea NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_business_documents_user ON business_documents (user_id, created_at);
