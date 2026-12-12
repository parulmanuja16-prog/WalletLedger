CREATE TABLE users (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name VARCHAR(200) NOT NULL,
    email VARCHAR(320) NOT NULL,
    phone VARCHAR(32) NOT NULL,
    kyc_status VARCHAR(20) NOT NULL DEFAULT 'pending'
        CHECK (kyc_status IN ('pending', 'verified', 'rejected')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT users_email_unique UNIQUE (email),
    CONSTRAINT users_phone_unique UNIQUE (phone)
);

CREATE TABLE wallets (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    wallet_name VARCHAR(100) NOT NULL,
    currency_code CHAR(3) NOT NULL DEFAULT 'INR' CHECK (currency_code = 'INR'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT wallets_user_name_unique UNIQUE (user_id, wallet_name)
);

CREATE INDEX wallets_user_created_idx ON wallets (user_id, created_at DESC, id DESC);

CREATE TABLE account_types (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code VARCHAR(50) NOT NULL UNIQUE
        CHECK (code IN ('USER_WALLET', 'CASH_IN', 'CASH_OUT', 'FEE_REVENUE'))
);

INSERT INTO account_types (code)
VALUES ('USER_WALLET'), ('CASH_IN'), ('CASH_OUT'), ('FEE_REVENUE');

CREATE FUNCTION reject_account_type_mutation() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'account types are immutable';
END;
$$;

CREATE TRIGGER account_types_no_update_delete
    BEFORE UPDATE OR DELETE ON account_types
    FOR EACH ROW EXECUTE FUNCTION reject_account_type_mutation();

CREATE TABLE accounts (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    wallet_id BIGINT REFERENCES wallets (id) ON DELETE RESTRICT,
    account_type_id BIGINT NOT NULL REFERENCES account_types (id) ON DELETE RESTRICT,
    balance_paise BIGINT NOT NULL DEFAULT 0 CHECK (balance_paise >= 0 OR wallet_id IS NULL),
    currency_code CHAR(3) NOT NULL DEFAULT 'INR' CHECK (currency_code = 'INR'),
    account_status VARCHAR(20) NOT NULL DEFAULT 'active'
        CHECK (account_status IN ('active', 'frozen', 'closed')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT accounts_wallet_id_unique UNIQUE (wallet_id)
);

CREATE UNIQUE INDEX accounts_system_type_unique
    ON accounts (account_type_id, currency_code)
    WHERE wallet_id IS NULL;
CREATE INDEX accounts_type_idx ON accounts (account_type_id);

CREATE TABLE transfer_types (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code VARCHAR(50) NOT NULL UNIQUE
        CHECK (code IN ('top_up', 'peer_transfer', 'withdrawal', 'fee', 'reversal'))
);

INSERT INTO transfer_types (code)
VALUES ('top_up'), ('peer_transfer'), ('withdrawal'), ('fee'), ('reversal');

CREATE TABLE transfer_statuses (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code VARCHAR(50) NOT NULL UNIQUE
        CHECK (code IN ('pending', 'completed', 'failed', 'rejected', 'reversed'))
);

INSERT INTO transfer_statuses (code)
VALUES ('pending'), ('completed'), ('failed'), ('rejected'), ('reversed');

CREATE FUNCTION reject_transfer_lookup_mutation() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'transfer types and statuses are immutable';
END;
$$;

CREATE TRIGGER transfer_types_no_update_delete
    BEFORE UPDATE OR DELETE ON transfer_types
    FOR EACH ROW EXECUTE FUNCTION reject_transfer_lookup_mutation();

CREATE TRIGGER transfer_statuses_no_update_delete
    BEFORE UPDATE OR DELETE ON transfer_statuses
    FOR EACH ROW EXECUTE FUNCTION reject_transfer_lookup_mutation();

CREATE TABLE transfers (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_type_id BIGINT NOT NULL REFERENCES transfer_types (id) ON DELETE RESTRICT,
    transfer_status_id BIGINT NOT NULL REFERENCES transfer_statuses (id) ON DELETE RESTRICT,
    from_account_id BIGINT NOT NULL REFERENCES accounts (id) ON DELETE RESTRICT,
    to_account_id BIGINT NOT NULL REFERENCES accounts (id) ON DELETE RESTRICT,
    amount_paise BIGINT NOT NULL CHECK (amount_paise > 0),
    currency CHAR(3) NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
    initiated_by_user_id BIGINT REFERENCES users (id) ON DELETE RESTRICT,
    reversal_of_transfer_id BIGINT REFERENCES transfers (id) ON DELETE RESTRICT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT transfers_not_self_reversal CHECK (reversal_of_transfer_id IS NULL OR reversal_of_transfer_id <> id),
    CONSTRAINT transfers_distinct_accounts CHECK (from_account_id <> to_account_id)
);

CREATE INDEX transfers_type_created_idx ON transfers (transfer_type_id, created_at DESC, id DESC);
CREATE INDEX transfers_status_created_idx ON transfers (transfer_status_id, created_at DESC, id DESC);
CREATE INDEX transfers_from_account_created_idx ON transfers (from_account_id, created_at DESC, id DESC);
CREATE INDEX transfers_to_account_created_idx ON transfers (to_account_id, created_at DESC, id DESC);
CREATE UNIQUE INDEX transfers_single_reversal_idx
    ON transfers (reversal_of_transfer_id)
    WHERE reversal_of_transfer_id IS NOT NULL;
CREATE INDEX transfers_initiator_created_idx
    ON transfers (initiated_by_user_id, created_at DESC, id DESC)
    WHERE initiated_by_user_id IS NOT NULL;

CREATE FUNCTION require_pending_transfer_insert() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    status_code VARCHAR(50);
    type_code VARCHAR(50);
BEGIN
    SELECT code INTO status_code FROM transfer_statuses WHERE id = NEW.transfer_status_id;
    SELECT code INTO type_code FROM transfer_types WHERE id = NEW.transfer_type_id;

    IF status_code <> 'pending' THEN
        RAISE EXCEPTION 'transfers must be created with pending status';
    END IF;
    IF (type_code = 'reversal' AND NEW.reversal_of_transfer_id IS NULL)
       OR (type_code <> 'reversal' AND NEW.reversal_of_transfer_id IS NOT NULL) THEN
        RAISE EXCEPTION 'only reversal transfers may reference an original transfer';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER transfers_require_pending_insert
    BEFORE INSERT ON transfers
    FOR EACH ROW EXECUTE FUNCTION require_pending_transfer_insert();

CREATE TABLE ledger_entries (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id BIGINT NOT NULL REFERENCES transfers (id) ON DELETE RESTRICT,
    account_id BIGINT NOT NULL REFERENCES accounts (id) ON DELETE RESTRICT,
    direction VARCHAR(6) NOT NULL CHECK (direction IN ('debit', 'credit')),
    amount_paise BIGINT NOT NULL CHECK (amount_paise > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ledger_entries_id_account_unique UNIQUE (id, account_id)
);

CREATE INDEX ledger_entries_statement_idx
    ON ledger_entries (account_id, created_at DESC, id DESC);
CREATE INDEX ledger_entries_transfer_idx ON ledger_entries (transfer_id);

CREATE FUNCTION validate_ledger_entry_transfer_endpoint() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    source_account_id BIGINT;
    destination_account_id BIGINT;
BEGIN
    SELECT from_account_id, to_account_id
      INTO source_account_id, destination_account_id
      FROM transfers
     WHERE id = NEW.transfer_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'transfer % does not exist', NEW.transfer_id;
    END IF;

    IF NOT (
        (NEW.account_id = source_account_id AND NEW.direction = 'debit')
        OR (NEW.account_id = destination_account_id AND NEW.direction = 'credit')
    ) THEN
        RAISE EXCEPTION 'ledger entry account and direction do not match transfer endpoints';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_entries_validate_endpoint
    BEFORE INSERT ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION validate_ledger_entry_transfer_endpoint();

CREATE TABLE transfer_status_audits (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id BIGINT NOT NULL REFERENCES transfers (id) ON DELETE RESTRICT,
    old_status_id BIGINT NOT NULL REFERENCES transfer_statuses (id) ON DELETE RESTRICT,
    new_status_id BIGINT NOT NULL REFERENCES transfer_statuses (id) ON DELETE RESTRICT,
    actor_type VARCHAR(10) NOT NULL CHECK (actor_type IN ('user', 'admin', 'system')),
    actor_user_id BIGINT REFERENCES users (id) ON DELETE RESTRICT,
    actor_reference VARCHAR(200) NOT NULL,
    changed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT transfer_status_audits_status_change_check CHECK (old_status_id <> new_status_id)
);

CREATE INDEX transfer_status_audits_transfer_time_idx
    ON transfer_status_audits (transfer_id, changed_at DESC, id DESC);

CREATE TABLE statement_queries (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    account_id BIGINT NOT NULL REFERENCES accounts (id) ON DELETE RESTRICT,
    question TEXT NOT NULL,
    answer TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT statement_queries_id_account_unique UNIQUE (id, account_id)
);

CREATE INDEX statement_queries_user_time_idx
    ON statement_queries (user_id, created_at DESC, id DESC);

CREATE TABLE statement_query_entries (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    statement_query_id BIGINT NOT NULL,
    ledger_entry_id BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    CONSTRAINT statement_query_entries_query_account_fk
        FOREIGN KEY (statement_query_id, account_id)
        REFERENCES statement_queries (id, account_id) ON DELETE RESTRICT,
    CONSTRAINT statement_query_entries_entry_account_fk
        FOREIGN KEY (ledger_entry_id, account_id)
        REFERENCES ledger_entries (id, account_id) ON DELETE RESTRICT,
    CONSTRAINT statement_query_entries_unique UNIQUE (statement_query_id, ledger_entry_id)
);

CREATE INDEX statement_query_entries_entry_idx ON statement_query_entries (ledger_entry_id);

CREATE FUNCTION guard_account_balance() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    account_kind VARCHAR(50);
BEGIN
    SELECT code INTO account_kind FROM account_types WHERE id = NEW.account_type_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'account type % does not exist', NEW.account_type_id;
    END IF;

    IF (account_kind = 'USER_WALLET' AND NEW.wallet_id IS NULL)
       OR (account_kind <> 'USER_WALLET' AND NEW.wallet_id IS NOT NULL) THEN
        RAISE EXCEPTION 'wallet_id must be set only for USER_WALLET accounts';
    END IF;

    IF NEW.wallet_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM wallets
         WHERE id = NEW.wallet_id AND currency_code = NEW.currency_code
    ) THEN
        RAISE EXCEPTION 'account currency must match its wallet currency';
    END IF;

    IF TG_OP = 'INSERT' AND NEW.balance_paise <> 0 THEN
        RAISE EXCEPTION 'accounts must start with a zero balance';
    END IF;
    IF TG_OP = 'UPDATE' AND (
        NEW.wallet_id IS DISTINCT FROM OLD.wallet_id
        OR NEW.account_type_id IS DISTINCT FROM OLD.account_type_id
        OR NEW.currency_code IS DISTINCT FROM OLD.currency_code
    ) THEN
        RAISE EXCEPTION 'account ownership, type, and currency are immutable';
    END IF;
    IF TG_OP = 'UPDATE' AND NEW.balance_paise IS DISTINCT FROM OLD.balance_paise AND pg_trigger_depth() < 2 THEN
        RAISE EXCEPTION 'account balances may only change through ledger entries';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER accounts_balance_guard
    BEFORE INSERT OR UPDATE ON accounts
    FOR EACH ROW EXECUTE FUNCTION guard_account_balance();

CREATE FUNCTION require_wallet_account() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
          FROM accounts a
          JOIN account_types t ON t.id = a.account_type_id
         WHERE a.wallet_id = NEW.id AND t.code = 'USER_WALLET'
    ) THEN
        RAISE EXCEPTION 'wallet % must have exactly one USER_WALLET account', NEW.id;
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER wallets_require_account
    AFTER INSERT ON wallets
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION require_wallet_account();

CREATE FUNCTION protect_wallet_identity() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.user_id IS DISTINCT FROM OLD.user_id
       OR NEW.currency_code IS DISTINCT FROM OLD.currency_code
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'wallet owner, currency, and creation time are immutable';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER wallets_protect_identity
    BEFORE UPDATE ON wallets
    FOR EACH ROW EXECUTE FUNCTION protect_wallet_identity();

CREATE FUNCTION protect_wallet_account_delete() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.wallet_id IS NOT NULL THEN
        RAISE EXCEPTION 'a wallet account cannot be deleted';
    END IF;
    RETURN OLD;
END;
$$;

CREATE TRIGGER accounts_protect_wallet_delete
    BEFORE DELETE ON accounts
    FOR EACH ROW EXECUTE FUNCTION protect_wallet_account_delete();

CREATE FUNCTION apply_ledger_entry_to_balance() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
        account_currency CHAR(3);
        account_kind VARCHAR(50);
        balance_delta BIGINT;
BEGIN
        SELECT a.currency_code, t.code
            INTO account_currency, account_kind
            FROM accounts a
            JOIN account_types t ON t.id = a.account_type_id
             WHERE a.id = NEW.account_id
       FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'account % does not exist', NEW.account_id;
    END IF;

        IF account_currency <> (SELECT currency FROM transfers WHERE id = NEW.transfer_id) THEN
        RAISE EXCEPTION 'ledger entry and transfer currencies do not match';
    END IF;

        balance_delta := CASE WHEN NEW.direction = 'credit' THEN NEW.amount_paise ELSE -NEW.amount_paise END;

    UPDATE accounts
             SET balance_paise = balance_paise + balance_delta
     WHERE id = NEW.account_id
             AND (account_kind <> 'USER_WALLET' OR balance_paise + balance_delta >= 0);

    IF NOT FOUND THEN
        RAISE EXCEPTION 'wallet account % has insufficient funds', NEW.account_id
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_entries_update_balance
    AFTER INSERT ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION apply_ledger_entry_to_balance();

CREATE FUNCTION reject_ledger_entry_mutation() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'ledger entries are append-only';
END;
$$;

CREATE TRIGGER ledger_entries_no_update_delete
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_entry_mutation();

CREATE FUNCTION protect_transfer_update() RETURNS TRIGGER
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
            (old_status_code = 'pending' AND new_status_code IN ('completed', 'failed', 'rejected'))
            OR (old_status_code = 'completed' AND new_status_code = 'reversed')
        ) THEN
            RAISE EXCEPTION 'invalid transfer status transition: % -> %', old_status_code, new_status_code;
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER transfers_protect_update
    BEFORE UPDATE ON transfers
    FOR EACH ROW EXECUTE FUNCTION protect_transfer_update();

CREATE FUNCTION audit_transfer_status_change() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    audit_actor_type VARCHAR(10);
    audit_actor_user_id BIGINT;
    audit_actor_reference VARCHAR(200);
BEGIN
    IF NEW.transfer_status_id IS DISTINCT FROM OLD.transfer_status_id THEN
        audit_actor_type := COALESCE(NULLIF(current_setting('app.actor_type', TRUE), ''), 'system');
        audit_actor_user_id := NULLIF(current_setting('app.actor_user_id', TRUE), '')::BIGINT;
        audit_actor_reference := COALESCE(NULLIF(current_setting('app.actor_reference', TRUE), ''), 'database');

        INSERT INTO transfer_status_audits (
            transfer_id, old_status_id, new_status_id, actor_type, actor_user_id, actor_reference
        ) VALUES (
            NEW.id, OLD.transfer_status_id, NEW.transfer_status_id,
            audit_actor_type, audit_actor_user_id, audit_actor_reference
        );
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER transfers_audit_status_change
    AFTER UPDATE OF transfer_status_id ON transfers
    FOR EACH ROW EXECUTE FUNCTION audit_transfer_status_change();

CREATE FUNCTION reject_transfer_audit_mutation() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'transfer status audits are append-only';
END;
$$;

CREATE TRIGGER transfer_status_audits_no_update_delete
    BEFORE UPDATE OR DELETE ON transfer_status_audits
    FOR EACH ROW EXECUTE FUNCTION reject_transfer_audit_mutation();

CREATE FUNCTION assert_transfer_balanced() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    checked_transfer_id BIGINT;
    transfer_row transfers%ROWTYPE;
    transfer_status_code VARCHAR(50);
    transfer_type_code VARCHAR(50);
    entry_count BIGINT;
    debit_total NUMERIC;
    credit_total NUMERIC;
    source_debit_total NUMERIC;
    destination_credit_total NUMERIC;
    other_entry_count BIGINT;
    original_transfer transfers%ROWTYPE;
    original_status_code VARCHAR(50);
    original_type_code VARCHAR(50);
    reversal_transfer transfers%ROWTYPE;
    reversal_status_code VARCHAR(50);
BEGIN
    checked_transfer_id := CASE WHEN TG_TABLE_NAME = 'transfers' THEN NEW.id ELSE NEW.transfer_id END;

    SELECT * INTO transfer_row FROM transfers WHERE id = checked_transfer_id;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;

    SELECT code INTO transfer_status_code
      FROM transfer_statuses WHERE id = transfer_row.transfer_status_id;
    SELECT code INTO transfer_type_code
      FROM transfer_types WHERE id = transfer_row.transfer_type_id;

    SELECT COUNT(*),
           COALESCE(SUM(amount_paise) FILTER (WHERE direction = 'debit'), 0),
           COALESCE(SUM(amount_paise) FILTER (WHERE direction = 'credit'), 0),
           COALESCE(SUM(amount_paise) FILTER (
               WHERE account_id = transfer_row.from_account_id AND direction = 'debit'
           ), 0),
           COALESCE(SUM(amount_paise) FILTER (
               WHERE account_id = transfer_row.to_account_id AND direction = 'credit'
           ), 0),
           COUNT(*) FILTER (
               WHERE account_id NOT IN (transfer_row.from_account_id, transfer_row.to_account_id)
           )
      INTO entry_count, debit_total, credit_total,
           source_debit_total, destination_credit_total, other_entry_count
      FROM ledger_entries
     WHERE transfer_id = checked_transfer_id;

    IF transfer_status_code IN ('completed', 'reversed') THEN
        IF entry_count < 2
           OR debit_total <> credit_total
           OR debit_total <> transfer_row.amount_paise
           OR source_debit_total <> transfer_row.amount_paise
           OR destination_credit_total <> transfer_row.amount_paise
           OR other_entry_count <> 0 THEN
            RAISE EXCEPTION 'transfer % has unbalanced or incomplete ledger entries', checked_transfer_id
                USING ERRCODE = '23514';
        END IF;
    ELSIF entry_count <> 0 THEN
        RAISE EXCEPTION 'unposted transfer % cannot have ledger entries', checked_transfer_id
            USING ERRCODE = '23514';
    END IF;

    IF transfer_type_code = 'reversal' THEN
        SELECT * INTO original_transfer
          FROM transfers
         WHERE id = transfer_row.reversal_of_transfer_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'reversal transfer % has no original transfer', checked_transfer_id
                USING ERRCODE = '23514';
        END IF;
        SELECT tt.code, ts.code
          INTO original_type_code, original_status_code
          FROM transfers t
          JOIN transfer_types tt ON tt.id = t.transfer_type_id
          JOIN transfer_statuses ts ON ts.id = t.transfer_status_id
         WHERE t.id = original_transfer.id;

        IF original_type_code = 'reversal'
           OR original_status_code <> 'reversed'
           OR transfer_status_code <> 'completed'
           OR original_transfer.amount_paise <> transfer_row.amount_paise
           OR original_transfer.to_account_id <> transfer_row.from_account_id
           OR original_transfer.from_account_id <> transfer_row.to_account_id
           OR original_transfer.currency <> transfer_row.currency THEN
            RAISE EXCEPTION 'reversal transfer % does not match a reversed original', checked_transfer_id
                USING ERRCODE = '23514';
        END IF;

        IF (SELECT COUNT(*) FROM ledger_entries WHERE transfer_id = original_transfer.id)
             <> (SELECT COUNT(*) FROM ledger_entries WHERE transfer_id = transfer_row.id)
           OR EXISTS (
               SELECT account_id, direction, amount_paise
                 FROM ledger_entries
                WHERE transfer_id = original_transfer.id
               EXCEPT ALL
               SELECT account_id,
                      CASE direction WHEN 'debit' THEN 'credit' ELSE 'debit' END,
                      amount_paise
                 FROM ledger_entries
                WHERE transfer_id = transfer_row.id
           ) THEN
            RAISE EXCEPTION 'reversal transfer % does not mirror original ledger entries', checked_transfer_id
                USING ERRCODE = '23514';
        END IF;
    ELSIF transfer_status_code = 'reversed' THEN
        SELECT * INTO reversal_transfer
          FROM transfers
         WHERE reversal_of_transfer_id = transfer_row.id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'transfer % has no reversal transfer', checked_transfer_id
                USING ERRCODE = '23514';
        END IF;
        SELECT code INTO reversal_status_code
          FROM transfer_statuses WHERE id = reversal_transfer.transfer_status_id;
        IF reversal_status_code <> 'completed' THEN
            RAISE EXCEPTION 'transfer % cannot be reversed without a completed reversal transfer', checked_transfer_id
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER transfers_balance_check
    AFTER INSERT OR UPDATE ON transfers
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION assert_transfer_balanced();

CREATE CONSTRAINT TRIGGER ledger_entries_balance_check
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION assert_transfer_balanced();

CREATE FUNCTION validate_statement_query_owner() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
          FROM accounts a
          JOIN wallets w ON w.id = a.wallet_id
          JOIN account_types t ON t.id = a.account_type_id
         WHERE a.id = NEW.account_id
           AND w.user_id = NEW.user_id
           AND t.code = 'USER_WALLET'
    ) THEN
        RAISE EXCEPTION 'statement query account must be a wallet owned by its user';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER statement_queries_owner_guard
    BEFORE INSERT OR UPDATE OF user_id, account_id ON statement_queries
    FOR EACH ROW EXECUTE FUNCTION validate_statement_query_owner();

INSERT INTO accounts (account_type_id, currency_code)
SELECT id, 'INR'
  FROM account_types
 WHERE code IN ('CASH_IN', 'CASH_OUT', 'FEE_REVENUE');