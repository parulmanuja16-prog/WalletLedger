CREATE TABLE idempotency_keys (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT,
    idempotency_key UUID NOT NULL,
    request_hash BYTEA NOT NULL CHECK (octet_length(request_hash) = 32),
    status VARCHAR(20) NOT NULL CHECK (status IN ('processing', 'completed')),
    response_code SMALLINT,
    response_body BYTEA,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT idempotency_keys_user_key_unique
        UNIQUE NULLS NOT DISTINCT (user_id, idempotency_key),
    CONSTRAINT idempotency_keys_response_check CHECK (
        (status = 'processing' AND response_code IS NULL AND response_body IS NULL)
        OR
        (status = 'completed' AND response_code IS NOT NULL AND response_body IS NOT NULL)
    )
);
