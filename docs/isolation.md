# PostgreSQL Isolation and Transfer Locking

These observations were reproduced with PostgreSQL 16.16 from the project's
`compose.yaml`. Use a scratch database: the examples create `isolation_demo_*`
tables and functions. Start two terminals and open a psql session in each:

```text
docker compose up -d postgres
docker compose exec postgres psql -U myuser -d mydatabase
```

In either session, create the fixture once:

```sql
CREATE TABLE isolation_demo_wallets (
    id INTEGER PRIMARY KEY,
    owner_name TEXT NOT NULL
);
CREATE TABLE isolation_demo_accounts (
    id INTEGER PRIMARY KEY,
    wallet_id INTEGER NOT NULL UNIQUE REFERENCES isolation_demo_wallets(id),
    balance_paise BIGINT NOT NULL
);
INSERT INTO isolation_demo_wallets VALUES (1, 'Alice');
INSERT INTO isolation_demo_accounts VALUES (1, 1, 100);
```

Run each Session A command one statement at a time. While it sleeps, enter the
corresponding Session B commands in the second psql window.

## 1. Read Committed

Reset the fixture first:

```sql
UPDATE isolation_demo_accounts SET balance_paise = 100 WHERE id = 1;
```

Session A:

```sql
BEGIN ISOLATION LEVEL READ COMMITTED;
SELECT balance_paise FROM isolation_demo_accounts WHERE id = 1;
SELECT pg_sleep(10);
SELECT balance_paise FROM isolation_demo_accounts WHERE id = 1;
COMMIT;
```

During the sleep, Session B runs:

```sql
UPDATE isolation_demo_accounts SET balance_paise = 150 WHERE id = 1;
```

Session A output:

```text
 balance_paise
---------------
           100
...
 balance_paise
---------------
           150
```

Yes. Under Read Committed, each statement sees a snapshot taken when that
statement starts, so A's second `SELECT` sees B's committed update.

## 2. Repeatable Read

Reset the balance to 100. In Session A, repeat the same sequence, changing the
first statement to:

```sql
BEGIN ISOLATION LEVEL REPEATABLE READ;
```

During the sleep, Session B again updates the balance to 150 and commits.
Session A's two reads are:

```text
 balance_paise
---------------
           100
...
 balance_paise
---------------
           100
```

Repeatable Read retains one transaction snapshot, so A continues to see the
value from its first read.

## 3. Serializable concurrent writes

Reset the balance to 100. Session A:

```sql
BEGIN ISOLATION LEVEL SERIALIZABLE;
SELECT balance_paise FROM isolation_demo_accounts WHERE id = 1;
SELECT pg_sleep(10);
UPDATE isolation_demo_accounts SET balance_paise = 90 WHERE id = 1;
COMMIT;
```

During the sleep, Session B runs:

```sql
BEGIN ISOLATION LEVEL SERIALIZABLE;
SELECT balance_paise FROM isolation_demo_accounts WHERE id = 1;
UPDATE isolation_demo_accounts SET balance_paise = 80 WHERE id = 1;
COMMIT;
```

Both initially read 100 and B commits. A then receives:

```text
ERROR:  could not serialize access due to concurrent update
```

Serializable prevents an outcome that cannot be explained by a serial ordering.
The application must retry a transaction aborted this way.

## 4. Repeatable Read with a join

Reset the fixture:

```sql
UPDATE isolation_demo_wallets SET owner_name = 'Alice' WHERE id = 1;
UPDATE isolation_demo_accounts SET balance_paise = 100 WHERE id = 1;
```

Session A:

```sql
BEGIN ISOLATION LEVEL REPEATABLE READ;
SELECT w.owner_name, a.balance_paise
  FROM isolation_demo_wallets w
  JOIN isolation_demo_accounts a ON a.wallet_id = w.id
 WHERE w.id = 1;
SELECT pg_sleep(10);
SELECT w.owner_name, a.balance_paise
  FROM isolation_demo_wallets w
  JOIN isolation_demo_accounts a ON a.wallet_id = w.id
 WHERE w.id = 1;
COMMIT;
```

During the sleep, Session B changes both rows and commits:

```sql
BEGIN;
UPDATE isolation_demo_wallets SET owner_name = 'Bob' WHERE id = 1;
UPDATE isolation_demo_accounts SET balance_paise = 150 WHERE id = 1;
COMMIT;
```

Both of A's joined reads returned the same row:

```text
 owner_name | balance_paise
------------+---------------
 Alice      |           100
```

The repeatable snapshot covers the joined tables as well as a single-table
query.

## Break it: check, then debit without a lock

The following isolated fixture intentionally has no balance constraint. The
function reads and checks a balance, waits so concurrent calls can all pass the
check, and only then debits. Create it in the scratch database:

```sql
CREATE TABLE isolation_demo_results (succeeded BOOLEAN NOT NULL);

CREATE FUNCTION demo_unsafe_debit(p_amount BIGINT) RETURNS BOOLEAN
LANGUAGE plpgsql AS $$
DECLARE observed_balance BIGINT;
BEGIN
    SELECT balance_paise INTO observed_balance
      FROM isolation_demo_accounts WHERE id = 1;
    IF observed_balance < p_amount THEN
        INSERT INTO isolation_demo_results VALUES (FALSE);
        RETURN FALSE;
    END IF;
    PERFORM pg_sleep(1);
    UPDATE isolation_demo_accounts
       SET balance_paise = balance_paise - p_amount
     WHERE id = 1;
    INSERT INTO isolation_demo_results VALUES (TRUE);
    RETURN TRUE;
END;
$$;
```

Start with 600 paise and run six calls concurrently from a bash shell:

```bash
docker compose exec -T postgres psql -U myuser -d mydatabase \
  -c 'TRUNCATE isolation_demo_results; UPDATE isolation_demo_accounts SET balance_paise = 600 WHERE id = 1;'
for i in 1 2 3 4 5 6; do
  docker compose exec -T postgres psql -U myuser -d mydatabase \
    -c 'SELECT demo_unsafe_debit(200);' &
done
wait
docker compose exec -T postgres psql -U myuser -d mydatabase -c \
  'SELECT count(*) FILTER (WHERE succeeded) AS successes,
          count(*) FILTER (WHERE NOT succeeded) AS rejected,
          (SELECT balance_paise FROM isolation_demo_accounts WHERE id = 1) AS final_balance
     FROM isolation_demo_results;'
```

Observed:

```text
 successes | rejected | final_balance
-----------+----------+---------------
         6 |        0 |          -600
```

All six read 600 before any debit and passed the check. The writes serialized,
but the stale check was not repeated under the lock, so the wallet overdrew.

## Fix it: lock, re-read, check, then debit

This version locks the row before reading the balance. Create it, reset the
fixture, and run the same six parallel calls (replace the function name in the
loop with `demo_locked_debit`):

```sql
CREATE FUNCTION demo_locked_debit(p_amount BIGINT) RETURNS BOOLEAN
LANGUAGE plpgsql AS $$
DECLARE observed_balance BIGINT;
BEGIN
    SELECT balance_paise INTO observed_balance
      FROM isolation_demo_accounts
     WHERE id = 1
     FOR UPDATE;
    IF observed_balance < p_amount THEN
        INSERT INTO isolation_demo_results VALUES (FALSE);
        RETURN FALSE;
    END IF;
    UPDATE isolation_demo_accounts
       SET balance_paise = balance_paise - p_amount
     WHERE id = 1;
    INSERT INTO isolation_demo_results VALUES (TRUE);
    RETURN TRUE;
END;
$$;
```

Reset the fixture before the second run:

```sql
TRUNCATE isolation_demo_results;
UPDATE isolation_demo_accounts SET balance_paise = 600 WHERE id = 1;
```

Run the same six-call bash loop above, replacing `demo_unsafe_debit` with
`demo_locked_debit`.

Observed with the same six concurrent 200-paise debits and 600-paise opening
balance:

```text
 successes | rejected | final_balance
-----------+----------+---------------
         3 |        3 |             0
```

Each caller waits for the row lock, then checks the balance left by the
previous commit. The first three succeed; the rest are rejected.

## WalletLedger transfer policy

Every `TransferService` operation uses `READ COMMITTED`. The idempotency filter
opens the outer transaction for POST requests at the same isolation level.
Before a peer transfer, top-up, or withdrawal proceeds, the service obtains
both account IDs, locks the two account rows using `SELECT ... FOR UPDATE
ORDER BY a.id`, and uses the balance returned by that locking query for the
funds check. The order is global by ascending `account_id`, so opposite
direction transfers request locks in the same order. The transaction then
inserts the transfer and ledger entries; database triggers update stored
balances and reject a wallet debit that would make its balance negative. Any
failure rolls back the transfer, entries, and balance changes together.

Read Committed plus these row locks is sufficient for the account-balance
invariant: every competing transfer must acquire the same account row lock and
re-check after the prior holder commits. Serializable would add predicate
tracking and can abort otherwise valid concurrent requests with serialization
failures, reducing throughput and requiring safe transaction retries. It is
useful when correctness depends on broader predicates or multiple rows that
cannot be protected by explicit locks, but it is unnecessary for this
per-account debit check.

Clean up the demonstration objects when finished:

```sql
DROP FUNCTION demo_unsafe_debit(BIGINT);
DROP FUNCTION demo_locked_debit(BIGINT);
DROP TABLE isolation_demo_results;
DROP TABLE isolation_demo_accounts;
DROP TABLE isolation_demo_wallets;
```