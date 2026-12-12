# Wallet Ledger Schema

The schema targets PostgreSQL 15+ and is created by Flyway migration `V1__create_wallet_ledger_schema.sql`.

## Noun Inventory

| Requirement noun | Stored as | Decision |
| --- | --- | --- |
| User | `users` | Store a user row, KYC status, and contact attributes. |
| Name, email, phone, KYC status | `users` columns | Direct user attributes; email and phone are unique but mutable and externally controlled, so neither is an identity key. |
| Wallet, wallet name, currency | `wallets` | Store the user's named INR wallet separately from its ledger account. |
| Account type | `account_types` | Store the fixed account kinds as lookup rows (`USER_WALLET`, `CASH_IN`, `CASH_OUT`, `FEE_REVENUE`) rather than repeating strings on each account. |
| Ledger account, balance | `accounts` | Every wallet has one linked user-wallet account; platform accounts have no wallet. Both use the same ledger and balance machinery. |
| Transfer type | `transfer_types` | Store the allowed transfer kinds (`top_up`, `peer_transfer`, `withdrawal`, `fee`, `reversal`) as immutable lookup rows. |
| Transfer status | `transfer_statuses` | Store the allowed lifecycle states (`pending`, `completed`, `failed`, `rejected`, `reversed`) as immutable lookup rows. |
| Transfer, source account, destination account, amount, creation time | `transfers` | A transfer is the durable business event; foreign keys classify its type/status and identify the accounts it moves value between. |
| Debit, credit, ledger entry | `ledger_entries` | Each positive amount is a separate row with direction stored independently. Rows are append-only. |
| Reversal | `transfers` | A reversal is a new transfer linked to its original transfer; it does not edit the original ledger rows. |
| Status change, actor, time | `transfer_status_audits` | Record every status change with prior/new status, actor context, and timestamp. |
| Statement question / answer | `statement_queries` | Persist the user's question and answer, scoped to one owned wallet. |
| Supporting statement rows | `statement_query_entries` | Mapping table records which exact ledger rows support an answer. |
| Transfer description, app server, job | Not separate tables | No durable attributes are required by the agreed requirements; use transfer type/ledger lines and service code. |

## Cardinalities

| Relationship | Cardinality | Foreign key / mapping decision |
| --- | --- | --- |
| User to wallet | One user has zero or many wallets; each wallet has exactly one user. | `wallets.user_id`. |
| Wallet to account | One wallet has exactly one user-wallet account; a system account has no wallet. | `accounts.wallet_id`, unique when present; a deferred constraint trigger requires each wallet's account by commit. |
| Account type to account | One account type classifies zero or many accounts; each account has exactly one type. | `accounts.account_type_id`; seeded type rows are immutable. |
| Transfer type to transfer | One transfer type classifies zero or many transfers; each transfer has exactly one type. | `transfers.transfer_type_id` references an immutable `transfer_types` row. |
| Transfer status to transfer | One status can describe zero or many transfers; each transfer has exactly one current status. | `transfers.transfer_status_id` references an immutable `transfer_statuses` row. |
| Account to outgoing transfer | An account can source many transfers; each transfer has exactly one source account. | `transfers.from_account_id`. |
| Account to incoming transfer | An account can receive many transfers; each transfer has exactly one destination account. | `transfers.to_account_id`; source and destination must differ. |
| User to initiated transfer | One user may initiate many transfers; a transfer has zero or one initiating user. | `transfers.initiated_by_user_id`; null permits platform-originated transfers. |
| Account to ledger entry | One account has many entries; each entry affects exactly one account. | `ledger_entries.account_id`. |
| Transfer to ledger entry | One posted transfer has two or more entries; each entry belongs to exactly one transfer. | `ledger_entries.transfer_id`; deferred constraint enforces count and balance. |
| Original transfer to reversal | One transfer has zero or one reversal; a reversal points to exactly one original. | Self-reference `transfers.reversal_of_transfer_id`, unique when present. |
| Transfer to status audit | One transfer has many status changes; each audit row refers to one transfer and records old/new status IDs. | `transfer_status_audits.transfer_id`, `old_status_id`, and `new_status_id`. |
| User to statement query | One user can ask many questions; each query belongs to one user and one wallet. | `statement_queries.user_id` and `account_id`; ownership is checked by a trigger. |
| Statement query to ledger entry | Many-to-many: a query can cite multiple rows and a row can support multiple queries. | `statement_query_entries`; composite foreign keys ensure evidence comes from the queried wallet. |

## Entity Relationship Diagram

```mermaid
erDiagram
    USERS ||--o{ WALLETS : owns
    WALLETS ||--|| ACCOUNTS : maps_to
    ACCOUNT_TYPES ||--o{ ACCOUNTS : classifies
    USERS o|--o{ TRANSFERS : initiates
    TRANSFER_TYPES ||--o{ TRANSFERS : classifies
    TRANSFER_STATUSES ||--o{ TRANSFERS : current_state
    ACCOUNTS ||--o{ TRANSFERS : source
    ACCOUNTS ||--o{ TRANSFERS : destination
    USERS ||--o{ STATEMENT_QUERIES : asks
    ACCOUNTS ||--o{ LEDGER_ENTRIES : affects
    TRANSFERS ||--o{ LEDGER_ENTRIES : posts
    TRANSFERS o|--o| TRANSFERS : reverses
    TRANSFERS ||--o{ TRANSFER_STATUS_AUDITS : changes
    TRANSFER_STATUSES ||--o{ TRANSFER_STATUS_AUDITS : old_state
    TRANSFER_STATUSES ||--o{ TRANSFER_STATUS_AUDITS : new_state
    ACCOUNTS ||--o{ STATEMENT_QUERIES : queried
    STATEMENT_QUERIES ||--o{ STATEMENT_QUERY_ENTRIES : cites
    LEDGER_ENTRIES ||--o{ STATEMENT_QUERY_ENTRIES : evidence
```

## Database Invariants and Query Indexes

- `transfers.amount_paise`, `ledger_entries.amount_paise`, and `accounts.balance_paise` use integer paise. Ledger amounts are positive and `direction` is either `debit` or `credit`; the application never represents a credit as a negative amount.
- At commit, each completed/reversed transfer must have at least two rows, equal debit and credit totals, and debit total equal to the transfer amount. An unposted transfer cannot have ledger rows.
- Every transfer has distinct `from_account_id` and `to_account_id` references. Ledger debits must be on the source account and credits on the destination; at commit, each side must total the transfer amount. Reversals swap the original endpoints.
- An `AFTER INSERT` trigger applies each ledger row to the account's stored balance. PostgreSQL row locking serializes concurrent updates to the same account; a wallet debit that would make its balance negative fails and rolls back the transaction. System account balances may be negative.
- Accounts must start at zero, and balance changes outside the ledger-entry trigger are rejected.
- Ledger rows reject both updates and deletes. Corrections use reversal transfers and new entries.
- Wallet ownership/currency and account wallet/type/currency cannot change after creation; account-type rows and status-audit rows are immutable.
- A reversal must have the same amount and currency as its original, reverse every original account/direction/amount line exactly, and be the original transfer's only reversal.
- Transfer types and statuses are seeded immutable lookup rows; `transfers` stores their IDs, not copied text. Status changes are restricted to valid transitions and automatically written to `transfer_status_audits` with old/new status foreign keys. The application sets transaction-local `app.actor_type`, optional `app.actor_user_id`, and `app.actor_reference` before changing status; missing actor context is recorded as `system` / `database`.
- Transfers must be inserted as `pending`, so a completed/failed/rejected state can only be reached through an audited status transition.
- `ledger_entries_statement_idx` supports a wallet statement ordered by `(created_at DESC, id DESC)`. Other indexes cover transfer lookup and audit history. Avoid adding indexes without a query that needs them because every index adds write cost.
- Statement-query evidence is restricted by composite foreign keys to ledger rows on the same wallet, and a trigger verifies that the wallet belongs to the requesting user.

## Local Development

Flyway applies migrations from `src/main/resources/db/migration` on application startup. `compose.yaml` pins PostgreSQL 16, which satisfies the PostgreSQL 15+ requirement. The system cash-in, cash-out, and fee-revenue accounts are inserted by the initial migration.