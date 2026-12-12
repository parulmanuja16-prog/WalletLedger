# Statement pagination: OFFSET and keyset plans

The offset endpoint uses the required stable ordering and SQL pagination:

```sql
ORDER BY le.created_at DESC, le.id DESC
LIMIT ? OFFSET ?
```

For large/deep pages, `GET /wallets/{walletId}/statement/cursor` uses keyset
pagination on the same unique ordering tuple:

```sql
AND (le.created_at, le.id) < (?, ?)
ORDER BY le.created_at DESC, le.id DESC
LIMIT ?
```

The cursor endpoint fetches `size + 1` rows to determine whether there is a
next page, returns at most `size` rows, and encodes the final returned
`(created_at, id)` as `nextCursor`. Its SQL does not run a total-row count.

## Reproduce the benchmark

These plans were measured on PostgreSQL 16.16 using 300,000 ledger-like rows
for one account, with an index matching the production statement index. The
benchmark tables are isolated and can be dropped after measurement.

```sql
CREATE TABLE pagination_bench_transfer_types (id SMALLINT PRIMARY KEY, code TEXT NOT NULL);
CREATE TABLE pagination_bench_transfer_statuses (id SMALLINT PRIMARY KEY, code TEXT NOT NULL);
CREATE TABLE pagination_bench_transfers (
    id BIGINT PRIMARY KEY,
    transfer_type_id SMALLINT NOT NULL,
    transfer_status_id SMALLINT NOT NULL
);
CREATE TABLE pagination_bench_entries (
    id BIGINT PRIMARY KEY,
    transfer_id BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    direction TEXT NOT NULL,
    amount_paise BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

INSERT INTO pagination_bench_transfer_types VALUES (1, 'peer_transfer');
INSERT INTO pagination_bench_transfer_statuses VALUES (1, 'completed');
INSERT INTO pagination_bench_transfers SELECT g, 1, 1 FROM generate_series(1, 300000) g;
INSERT INTO pagination_bench_entries
SELECT g, g, 42, CASE WHEN g % 2 = 0 THEN 'debit' ELSE 'credit' END,
       100 + (g % 10000), TIMESTAMPTZ '2026-12-10 12:00:00+00' - g * INTERVAL '1 second'
  FROM generate_series(1, 300000) g;
CREATE INDEX pagination_bench_statement_idx
    ON pagination_bench_entries (account_id, created_at DESC, id DESC);
ANALYZE pagination_bench_entries;
ANALYZE pagination_bench_transfers;
```

The cursor immediately before the page starting at offset 100,000 is
`(2026-12-09 08:13:20+00, 100000)`. Both plans below select the same twenty
entries after this position.

Offset plan:

```sql
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)
SELECT le.id, le.transfer_id, le.direction, le.amount_paise, le.created_at,
       tt.code AS transfer_type, ts.code AS transfer_status
  FROM pagination_bench_entries le
  JOIN pagination_bench_transfers t ON t.id = le.transfer_id
  JOIN pagination_bench_transfer_types tt ON tt.id = t.transfer_type_id
  JOIN pagination_bench_transfer_statuses ts ON ts.id = t.transfer_status_id
 WHERE le.account_id = 42
 ORDER BY le.created_at DESC, le.id DESC
 LIMIT 20 OFFSET 100000;
```

Key observed plan values:

```text
Limit: actual rows=20
  Nested Loop: actual rows=100020
    Gather Merge: actual rows=100020
      Parallel Index Scan using pagination_bench_statement_idx: actual rows=50232 loops=2
      Index Scan on pagination_bench_transfers: loops=100465
Buffers: shared hit=403555 read=3
Execution Time: 380.777 ms
```

Keyset plan:

```sql
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)
SELECT le.id, le.transfer_id, le.direction, le.amount_paise, le.created_at,
       tt.code AS transfer_type, ts.code AS transfer_status
  FROM pagination_bench_entries le
  JOIN pagination_bench_transfers t ON t.id = le.transfer_id
  JOIN pagination_bench_transfer_types tt ON tt.id = t.transfer_type_id
  JOIN pagination_bench_transfer_statuses ts ON ts.id = t.transfer_status_id
 WHERE le.account_id = 42
   AND (le.created_at, le.id) < (TIMESTAMPTZ '2026-12-09 08:13:20+00', 100000)
 ORDER BY le.created_at DESC, le.id DESC
 LIMIT 20;
```

Key observed plan values:

```text
Limit: actual rows=20
  Nested Loop: actual rows=20
    Index Scan using pagination_bench_statement_idx: actual rows=20
      Index Cond: account_id = 42 AND ROW(created_at, id) < ROW(cursor timestamp, 100000)
    Index Scan on pagination_bench_transfers: loops=20
Buffers: shared hit=87 read=1
Execution Time: 2.046 ms
```

The offset plan can use the ordering index, but it still has to walk and discard
the first 100,000 qualifying ledger rows. Because transfer metadata is joined
for each row, it also performs about 100,000 transfer lookups before returning
the requested twenty. The cursor predicate becomes an index range condition:
PostgreSQL seeks to the cursor tuple and reads only the next page, resulting
here in about 20 transfer lookups. The exact timings and buffer counts vary
with cache state and hardware; the difference in rows visited grows with the
offset.

The benchmark values above do not include the separate `COUNT(*)` executed by
the legacy offset endpoint to report `totalElements`/`totalPages`; that count
is also proportional to ledger size. Cursor mode avoids that count and instead
returns `nextCursor` (or `null` at the end).

Cleanup:

```sql
DROP TABLE pagination_bench_entries;
DROP TABLE pagination_bench_transfers;
DROP TABLE pagination_bench_transfer_types;
DROP TABLE pagination_bench_transfer_statuses;
```
