\set ON_ERROR_STOP on

BEGIN;

SELECT pg_advisory_xact_lock(hashtextextended('walletledger-seed-v1', 0));

CREATE TEMP TABLE seed_guard ON COMMIT DROP AS
SELECT NOT EXISTS (
    SELECT 1
      FROM transfers
     WHERE note LIKE 'seed:walletledger:v1:%'
) AS should_seed;

INSERT INTO users (name, email, phone)
SELECT 'Seed User ' || user_number,
       'walletledger-seed-v1-' || lpad(user_number::TEXT, 4, '0') || '@example.test',
       '+1555' || lpad(user_number::TEXT, 7, '0')
  FROM generate_series(1, 1000) AS series(user_number)
 CROSS JOIN seed_guard
 WHERE seed_guard.should_seed
ON CONFLICT (email) DO NOTHING;

INSERT INTO wallets (user_id, wallet_name)
SELECT u.id, 'Seed Wallet ' || wallet_number
  FROM users u
 CROSS JOIN generate_series(1, 2) AS series(wallet_number)
 CROSS JOIN seed_guard
 WHERE seed_guard.should_seed
   AND u.email LIKE 'walletledger-seed-v1-%@example.test'
ON CONFLICT (user_id, wallet_name) DO NOTHING;

INSERT INTO accounts (wallet_id, account_type_id)
SELECT w.id, at.id
  FROM wallets w
  JOIN users u ON u.id = w.user_id
  JOIN account_types at ON at.code = 'USER_WALLET'
 CROSS JOIN seed_guard
 WHERE seed_guard.should_seed
   AND u.email LIKE 'walletledger-seed-v1-%@example.test'
ON CONFLICT (wallet_id) DO NOTHING;

CREATE TEMP TABLE seed_wallet_accounts ON COMMIT DROP AS
SELECT w.id AS wallet_id,
       w.user_id,
       a.id AS account_id,
       row_number() OVER (ORDER BY u.email, w.wallet_name)::BIGINT AS wallet_number
  FROM wallets w
  JOIN users u ON u.id = w.user_id
  JOIN accounts a ON a.wallet_id = w.id
 WHERE u.email LIKE 'walletledger-seed-v1-%@example.test';

INSERT INTO transfers (
    transfer_type_id, transfer_status_id, from_account_id, to_account_id,
    amount_paise, currency, initiated_by_user_id, note
)
SELECT tt.id, ts.id, cash_in.id, swa.account_id,
       1000000, 'INR', swa.user_id,
       'seed:walletledger:v1:topup:' || swa.wallet_id
  FROM seed_wallet_accounts swa
  JOIN accounts cash_in ON cash_in.wallet_id IS NULL
  JOIN account_types cash_in_type ON cash_in_type.id = cash_in.account_type_id
                                 AND cash_in_type.code = 'CASH_IN'
  CROSS JOIN transfer_types tt
  CROSS JOIN transfer_statuses ts
  CROSS JOIN seed_guard
 WHERE seed_guard.should_seed
   AND tt.code = 'top_up'
   AND ts.code = 'pending';

INSERT INTO transfers (
    transfer_type_id, transfer_status_id, from_account_id, to_account_id,
    amount_paise, currency, initiated_by_user_id, note
)
SELECT tt.id, ts.id, source.account_id, destination.account_id,
       125, 'INR', source.user_id,
       'seed:walletledger:v1:peer:' || transfer_number
  FROM generate_series(1, 98000) AS series(transfer_number)
  JOIN seed_wallet_accounts source
    ON source.wallet_number = ((transfer_number - 1) % 2000) + 1
  JOIN seed_wallet_accounts destination
    ON destination.wallet_number = ((transfer_number + 999) % 2000) + 1
  CROSS JOIN transfer_types tt
  CROSS JOIN transfer_statuses ts
  CROSS JOIN seed_guard
 WHERE seed_guard.should_seed
   AND tt.code = 'peer_transfer'
   AND ts.code = 'pending';

INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_paise)
SELECT t.id, t.from_account_id, 'debit', t.amount_paise
  FROM transfers t
 CROSS JOIN seed_guard
 WHERE seed_guard.should_seed
   AND t.note LIKE 'seed:walletledger:v1:topup:%';

INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_paise)
SELECT t.id, t.to_account_id, 'credit', t.amount_paise
  FROM transfers t
 CROSS JOIN seed_guard
 WHERE seed_guard.should_seed
   AND t.note LIKE 'seed:walletledger:v1:topup:%';

INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_paise)
SELECT t.id, t.from_account_id, 'debit', t.amount_paise
  FROM transfers t
 CROSS JOIN seed_guard
 WHERE seed_guard.should_seed
   AND t.note LIKE 'seed:walletledger:v1:peer:%';

INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_paise)
SELECT t.id, t.to_account_id, 'credit', t.amount_paise
  FROM transfers t
 CROSS JOIN seed_guard
 WHERE seed_guard.should_seed
   AND t.note LIKE 'seed:walletledger:v1:peer:%';

SELECT set_config('app.actor_type', 'system', TRUE),
       set_config('app.actor_reference', 'scripts/seed.sql', TRUE);

UPDATE transfers
   SET transfer_status_id = ts.id
  FROM transfer_statuses ts, seed_guard
 WHERE seed_guard.should_seed
   AND ts.code = 'completed'
   AND transfers.note LIKE 'seed:walletledger:v1:%';

COMMIT;

SELECT COUNT(DISTINCT u.id) AS seeded_users,
       COUNT(DISTINCT w.id) AS seeded_wallets,
       COUNT(DISTINCT t.id) AS seeded_transfers
  FROM users u
  JOIN wallets w ON w.user_id = u.id
  JOIN transfers t ON t.initiated_by_user_id = u.id
 WHERE u.email LIKE 'walletledger-seed-v1-%@example.test'
   AND t.note LIKE 'seed:walletledger:v1:%';
