ALTER TABLE transfers
    ADD COLUMN note TEXT;

ALTER TABLE transfer_statuses
    DROP CONSTRAINT transfer_statuses_code_check;

ALTER TABLE transfer_statuses
    ADD CONSTRAINT transfer_statuses_code_check
        CHECK (code IN ('pending', 'held', 'completed', 'failed', 'rejected', 'reversed'));

INSERT INTO transfer_statuses (code)
VALUES ('held');

CREATE OR REPLACE FUNCTION protect_transfer_update() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    old_status_code VARCHAR(50);
    new_status_code VARCHAR(50);
BEGIN
    IF NEW.transfer_type_id IS DISTINCT FROM OLD.transfer_type_id
         OR NEW.from_account_id IS DISTINCT FROM OLD.from_account_id
         OR NEW.to_account_id IS DISTINCT FROM OLD.to_account_id
         OR NEW.amount_paise IS DISTINCT FROM OLD.amount_paise
         OR NEW.currency IS DISTINCT FROM OLD.currency
         OR NEW.initiated_by_user_id IS DISTINCT FROM OLD.initiated_by_user_id
         OR NEW.reversal_of_transfer_id IS DISTINCT FROM OLD.reversal_of_transfer_id
         OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'transfer details are immutable';
    END IF;

    IF NEW.transfer_status_id IS DISTINCT FROM OLD.transfer_status_id THEN
        SELECT code INTO old_status_code FROM transfer_statuses WHERE id = OLD.transfer_status_id;
        SELECT code INTO new_status_code FROM transfer_statuses WHERE id = NEW.transfer_status_id;

        IF NOT (
            (old_status_code = 'pending' AND new_status_code IN ('completed', 'held', 'failed', 'rejected'))
            OR (old_status_code = 'completed' AND new_status_code = 'reversed')
        ) THEN
            RAISE EXCEPTION 'invalid transfer status transition: % -> %', old_status_code, new_status_code;
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TABLE risk_rules (
    code VARCHAR(50) PRIMARY KEY,
    description TEXT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    threshold_value NUMERIC(20, 4) NOT NULL CHECK (threshold_value > 0),
    window_seconds BIGINT NOT NULL DEFAULT 0 CHECK (window_seconds >= 0),
    action VARCHAR(10) NOT NULL CHECK (action IN ('hold', 'flag'))
);

INSERT INTO risk_rules (code, description, threshold_value, window_seconds, action)
VALUES
    ('velocity', 'Hold when a wallet makes more than five outgoing transfers in ten minutes.',
     5, 600, 'hold'),
    ('amount_spike', 'Hold when a transfer exceeds five times the wallet''s average outgoing transfer amount over 30 days.',
     5, 2592000, 'hold'),
    ('new_payee_large', 'Flag but allow the first transfer to a recipient when the amount exceeds 10,000 INR.',
     1000000, 0, 'flag');

CREATE TABLE risk_flags (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id BIGINT NOT NULL REFERENCES transfers (id) ON DELETE RESTRICT,
    wallet_id BIGINT NOT NULL REFERENCES wallets (id) ON DELETE RESTRICT,
    rule_code VARCHAR(50) NOT NULL REFERENCES risk_rules (code) ON DELETE RESTRICT,
    flagged_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    explanation_status VARCHAR(20) NOT NULL DEFAULT 'pending'
        CHECK (explanation_status IN ('pending', 'completed', 'failed')),
    explanation TEXT,
    label VARCHAR(20) CHECK (label IN ('likely_ok', 'review', 'likely_fraud')),
    last_error TEXT,
    CONSTRAINT risk_flags_transfer_rule_unique UNIQUE (transfer_id, rule_code),
    CONSTRAINT risk_flags_explanation_check CHECK (
        (explanation_status = 'completed' AND explanation IS NOT NULL AND label IS NOT NULL)
        OR explanation_status <> 'completed'
    )
);

CREATE INDEX risk_flags_pending_idx
    ON risk_flags (flagged_at, id)
    WHERE explanation_status IN ('pending', 'failed');

CREATE TABLE statement_qa_queries (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    question TEXT NOT NULL,
    question_type SMALLINT NOT NULL CHECK (question_type BETWEEN 1 AND 4),
    answer TEXT NOT NULL,
    amount_paise BIGINT,
    transfer_count BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT statement_qa_queries_id_user_unique UNIQUE (id, user_id)
);

CREATE INDEX statement_qa_queries_user_time_idx
    ON statement_qa_queries (user_id, created_at DESC, id DESC);

CREATE TABLE statement_qa_query_entries (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    statement_query_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    ledger_entry_id BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    CONSTRAINT statement_qa_query_entries_query_user_fk
        FOREIGN KEY (statement_query_id, user_id)
        REFERENCES statement_qa_queries (id, user_id) ON DELETE RESTRICT,
    CONSTRAINT statement_qa_query_entries_entry_account_fk
        FOREIGN KEY (ledger_entry_id, account_id)
        REFERENCES ledger_entries (id, account_id) ON DELETE RESTRICT,
    CONSTRAINT statement_qa_query_entries_unique
        UNIQUE (statement_query_id, ledger_entry_id)
);

CREATE INDEX statement_qa_query_entries_entry_idx
    ON statement_qa_query_entries (ledger_entry_id);

CREATE FUNCTION validate_statement_qa_query_entry_owner() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
          FROM accounts a
          JOIN wallets w ON w.id = a.wallet_id
         WHERE a.id = NEW.account_id
           AND w.user_id = NEW.user_id
    ) THEN
        RAISE EXCEPTION 'statement QA evidence must belong to the queried user';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER statement_qa_query_entries_owner_guard
    BEFORE INSERT OR UPDATE OF statement_query_id, user_id, account_id
    ON statement_qa_query_entries
    FOR EACH ROW EXECUTE FUNCTION validate_statement_qa_query_entry_owner();
