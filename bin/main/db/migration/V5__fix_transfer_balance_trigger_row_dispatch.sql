CREATE OR REPLACE FUNCTION assert_transfer_balanced() RETURNS TRIGGER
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
    checked_transfer_id := CASE
        WHEN TG_TABLE_NAME = 'transfers' THEN (to_jsonb(NEW)->>'id')::BIGINT
        ELSE (to_jsonb(NEW)->>'transfer_id')::BIGINT
    END;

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
