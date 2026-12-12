# WalletLedger

WalletLedger is a Spring Boot ledger and digital-wallet service backed by PostgreSQL. It provides user and wallet management, top-ups, withdrawals, peer-to-peer transfers, reversals, wallet statements, ledger reconciliation, transfer-risk checks, and natural-language questions about statement activity.

The application is designed to keep financial state correct under concurrent requests: wallet balances are derived and protected through append-only ledger entries, database triggers enforce accounting invariants, account rows are locked before debits, and every POST mutating request requires an idempotency key.

## Technology Stack

- Java 25
- Spring Boot 4.2
- Spring Web MVC
- Spring JDBC and JPA dependencies
- PostgreSQL 16
- Flyway migrations
- Docker and Docker Compose
- Gradle
- JUnit 5 and Spring test support
- OpenAI-compatible chat-completions API for statement Q&A and risk explanations

## Core Features

| Capability | Description |
| --- | --- |
| Users | Create users with a name, unique email, unique phone number, and pending KYC state. |
| Wallets | Create an INR wallet and automatically create its user-wallet ledger account. |
| Top-ups | Credit a wallet from the system `CASH_IN` account. |
| Withdrawals | Debit a wallet to the system `CASH_OUT` account. Held withdrawals are not posted until/if their status is changed externally. |
| Peer transfers | Move paise between two wallets while validating ownership, status, and available funds. |
| Reversals | Reverse one completed, non-reversal transfer using mirrored debit and credit entries. |
| Statements | Read wallet ledger entries newest first using offset pagination or keyset cursor pagination. |
| Statement Q&A | Ask supported natural-language questions and receive an answer with the supporting ledger entry IDs. |
| Risk checks | Hold or flag transfers according to velocity, amount-spike, and new-payee rules. |
| Reconciliation | Detect global, transfer, stored-balance, overdraft, and orphan ledger problems. |
| Idempotency | Replay completed POST responses and reject reused keys with a different request body. |
| Observability | Assign and return `X-Request-ID` for every request and expose Spring Actuator health endpoints. |

Amounts throughout the API are positive integer **paise**. `100 paise = INR 1`.

## Project Structure

```text
WalletLedger/
├── src/main/java/com/airtribe/payment/WalletLedger/
│   ├── controller/         HTTP endpoints and exception mapping
│   ├── dto/                Request and response records
│   ├── entity/             JPA entity types
│   ├── filter/             Request-ID and idempotency filters
│   ├── llm/                OpenAI-compatible LLM client and fallback client
│   ├── repository/         JDBC/JPA data access
│   └── service/            Wallet, transfer, reconciliation, risk, and Q&A logic
├── src/main/resources/
│   ├── application.yaml    Application and worker configuration
│   └── db/migration/       Flyway V1-V5 database migrations
├── src/test/java/          Unit and PostgreSQL integration tests
├── scripts/seed.sql        Reproducible 1,000-user/2,000-wallet/98,000-peer seed
├── docs/
│   ├── schema.md           Schema nouns, cardinalities, and invariants
│   ├── isolation.md        PostgreSQL isolation and row-locking experiment
│   └── statement-pagination.md
│                              Offset versus keyset pagination benchmark
├── compose.yaml            PostgreSQL, API, and worker containers
├── Dockerfile              Multi-stage Java 25 API image
├── build.gradle
└── WalletLedger.postman_collection.json
```

## Running the Application

### Docker Compose

Docker Compose starts PostgreSQL, the API, and a separate scheduled-worker process:

```powershell
docker compose up --build
```

The API is exposed at `http://localhost:8080`. PostgreSQL is exposed at `localhost:5432`.

The API container disables the worker by default. The worker container uses `--spring.main.web-application-type=none --app.worker.enabled=true`, enabling reconciliation and risk-explanation schedulers without starting another HTTP server.

Stop everything while retaining database data:

```powershell
docker compose down
```

Remove PostgreSQL data as well:

```powershell
docker compose down -v
```

### Local Gradle Run

Start PostgreSQL:

```powershell
docker compose up -d postgres
```

Set the datasource and run the application:

```powershell
$env:SPRING_DATASOURCE_URL="jdbc:postgresql://localhost:5432/walletledger"
$env:SPRING_DATASOURCE_USERNAME="walletledger"
$env:SPRING_DATASOURCE_PASSWORD="walletledger"
.\gradlew.bat bootRun
```

The application requires Java 25 and the `JAVA_TOOL_OPTIONS=-Duser.timezone=UTC` setting is recommended for deterministic timestamps.

### Configuration

| Setting | Default | Purpose |
| --- | --- | --- |
| `SPRING_DATASOURCE_URL` | Compose supplies JDBC URL | PostgreSQL connection URL |
| `SPRING_DATASOURCE_USERNAME` | `walletledger` | Database user |
| `SPRING_DATASOURCE_PASSWORD` | `walletledger` | Database password |
| `APP_WORKER_ENABLED` | `false` | Enables scheduled workers |
| `RECONCILIATION_CRON` | `0 0 * * * *` | Reconciliation schedule |
| `RISK_EXPLANATION_CRON` | `0 0 2 * * *` | Risk-explanation schedule |
| `OPENAI_KEY` | empty | API key for the configured LLM provider |
| `LLM_BASE_URL` | `https://api.openai.com/v1` | OpenAI-compatible base URL |
| `LLM_MODEL` | `gpt-4o-mini` | Chat-completions model |

When no LLM key is configured, statement Q&A and scheduled risk explanations use an unavailable-client fallback and reject/skip the corresponding LLM operation rather than generating invented answers.

### Health Check

```text
GET /actuator/health
```

```json
{
  "status": "UP"
}
```

## HTTP API

Every mutating `POST` request requires a single `Idempotency-Key` header containing a UUID:

```text
Idempotency-Key: 8b38f5eb-641a-4d0c-a3a2-5fd5f5ec30e8
```

Every response contains `X-Request-ID`, a generated UUID that is also included in structured error bodies.

### Endpoint Summary

| Method | Endpoint | Success | Core behavior |
| --- | --- | --- | --- |
| POST | `/users` | `201 Created` | Create a user |
| POST | `/users/{userId}/wallets` | `201 Created` | Create a wallet and ledger account |
| POST | `/users/{userId}/statement/ask` | `200 OK` | Answer a supported statement question |
| GET | `/wallets/{walletId}/balance` | `200 OK` | Return wallet balance |
| GET | `/wallets/{walletId}/statement?page=0&size=20` | `200 OK` | Offset-paginated statement |
| GET | `/wallets/{walletId}/statement/cursor?cursor=&size=20` | `200 OK` | Keyset-paginated statement |
| POST | `/transfers/topup` | `201 Created` | Top up a wallet |
| POST | `/transfers/withdraw` | `201/202` | Complete or hold a withdrawal |
| POST | `/transfers` | `201/202` | Complete or hold a peer transfer |
| POST | `/transfers/{transferId}/reverse` | `201 Created` | Reverse a completed transfer |
| POST | `/admin/reconciliation/run` | `200 OK` | Start a reconciliation run |
| GET | `/admin/reconciliation/runs/{id}` | `200 OK` | Get a reconciliation report |
| GET | `/actuator/health` | `200 OK` | Application health |

### Create a User

Request:

```http
POST /users
Idempotency-Key: 8b38f5eb-641a-4d0c-a3a2-5fd5f5ec30e8
Content-Type: application/json

{
  "name": "Demo Sender",
  "email": "sender@example.test",
  "phone": "+15550123456"
}
```

Response `201 Created`:

```json
{
  "id": 1001,
  "name": "Demo Sender",
  "email": "sender@example.test",
  "phone": "+15550123456",
  "kycStatus": "pending",
  "createdAt": "2026-12-12T12:30:00Z"
}
```

Validation limits:

- `name`: nonblank, maximum 200 characters
- `email`: nonblank, valid email, maximum 320 characters
- `phone`: nonblank, maximum 32 characters
- email and phone must be unique

### Create a Wallet

Request:

```http
POST /users/1001/wallets
Idempotency-Key: 32429c99-8d9a-4a10-ae30-2df7e0a8b101
Content-Type: application/json

{
  "walletName": "Demo Sender Wallet"
}
```

Response `201 Created`:

```json
{
  "id": 2001,
  "userId": 1001,
  "walletName": "Demo Sender Wallet",
  "currencyCode": "INR",
  "accountId": 3001,
  "createdAt": "2026-12-12T12:31:00Z"
}
```

### Get Balance

```http
GET /wallets/2001/balance
```

```json
{
  "balancePaise": 100000,
  "currencyCode": "INR"
}
```

### Top Up

Request:

```http
POST /transfers/topup
Idempotency-Key: c64bf8b5-7bfc-4e7c-b72c-e09a5f0a1db4
Content-Type: application/json

{
  "initiatedByUserId": 1001,
  "walletId": 2001,
  "amountPaise": 100000,
  "note": "Demo funding"
}
```

Response `201 Created`:

```json
{
  "id": 4001,
  "walletId": 2001,
  "amountPaise": 100000,
  "currency": "INR",
  "status": "completed",
  "createdAt": "2026-12-12T12:32:00Z"
}
```

### Peer Transfer

Request:

```http
POST /transfers
Idempotency-Key: 6bf2c52d-2d69-4fd4-b4fb-a8e4c0dd1abc
Content-Type: application/json

{
  "initiatedByUserId": 1001,
  "fromWalletId": 2001,
  "toWalletId": 2002,
  "amountPaise": 1250,
  "note": "Dinner split"
}
```

Normal response `201 Created`:

```json
{
  "id": 4002,
  "fromWalletId": 2001,
  "toWalletId": 2002,
  "amountPaise": 1250,
  "currency": "INR",
  "status": "completed",
  "createdAt": "2026-12-12T12:33:00Z"
}
```

If a hold rule fires, the same endpoint returns `202 Accepted` and `status: "held"`:

```json
{
  "id": 4003,
  "fromWalletId": 2001,
  "toWalletId": 2002,
  "amountPaise": 1250,
  "currency": "INR",
  "status": "held",
  "createdAt": "2026-12-12T12:34:00Z"
}
```

Held transfers do not receive ledger entries.

### Withdrawal

Request:

```http
POST /transfers/withdraw
Idempotency-Key: 24fef9aa-b86f-49a9-b1fe-a29a944feec3
Content-Type: application/json

{
  "initiatedByUserId": 1001,
  "walletId": 2001,
  "amountPaise": 500,
  "note": "Cash withdrawal"
}
```

Response `201 Created` or `202 Accepted` with the same shape:

```json
{
  "id": 4004,
  "walletId": 2001,
  "amountPaise": 500,
  "currency": "INR",
  "status": "completed",
  "createdAt": "2026-12-12T12:35:00Z"
}
```

### Reverse a Transfer

```http
POST /transfers/4002/reverse
Idempotency-Key: 1eaf0f52-3bbf-477f-8183-efcb7bb70026
Content-Type: application/json

{}
```

Response `201 Created`:

```json
{
  "id": 4005,
  "originalTransferId": 4002,
  "amountPaise": 1250,
  "currency": "INR",
  "status": "completed",
  "createdAt": "2026-12-12T12:36:00Z"
}
```

The original transfer becomes `reversed`; only its first reversal is allowed.

### Wallet Statement

Offset request:

```http
GET /wallets/2001/statement?page=0&size=20
```

```json
{
  "entries": [
    {
      "id": 8002,
      "transferId": 4002,
      "direction": "debit",
      "amountPaise": 1250,
      "transferType": "peer_transfer",
      "transferStatus": "reversed",
      "createdAt": "2026-12-12T12:33:00Z"
    }
  ],
  "page": 0,
  "size": 20,
  "totalElements": 3,
  "totalPages": 1
}
```

The offset endpoint defaults to `page=0` and `size=20`.

Cursor request:

```http
GET /wallets/2001/statement/cursor?size=20
```

```json
{
  "entries": [
    {
      "id": 8002,
      "transferId": 4002,
      "direction": "debit",
      "amountPaise": 1250,
      "transferType": "peer_transfer",
      "transferStatus": "reversed",
      "createdAt": "2026-12-12T12:33:00Z"
    }
  ],
  "size": 20,
  "nextCursor": null
}
```

When `nextCursor` is present, pass it unchanged as `cursor` on the next request. Cursor page size must be from 1 to 200.

### Ask a Statement Question

Supported question types:

1. Total sent to a named person over an inclusive date range
2. Total received over an inclusive date range
3. Largest transfer over an inclusive date range
4. Number of transfers over an inclusive date range

Request:

```http
POST /users/1001/statement/ask
Idempotency-Key: 85eafdeb-b7ef-4be3-99a7-bfc44a218d02
Content-Type: application/json

{
  "question": "How much did I send to Rahul from 2026-01-01 to 2026-12-31?"
}
```

Example response:

```json
{
  "queryId": 9001,
  "type": 1,
  "answer": "You sent 1250 paise to Rahul between 2026-01-01 and 2026-12-31.",
  "amountPaise": 1250,
  "transferCount": 1,
  "transferIds": [4002],
  "ledgerEntryIds": [8001, 8002]
}
```

Unsupported questions return `400` with code `UNSUPPORTED_QUESTION`. Questions are parsed through an LLM, but the SQL result and evidence are generated from PostgreSQL after parsing and remain scoped to the requesting user's wallets.

### Run Reconciliation

```http
POST /admin/reconciliation/run
Idempotency-Key: 4a82f3cc-a7cb-43c1-b4fd-c9ce874e5ac9
Content-Type: application/json

{}
```

Example response:

```json
{
  "runId": 5001,
  "startedAt": "2026-12-12T12:40:00Z",
  "endedAt": "2026-12-12T12:40:01Z",
  "status": "completed",
  "counts": {
    "total": 0,
    "globalBalance": 0,
    "transferBalance": 0,
    "storedBalance": 0,
    "overdraft": 0,
    "orphaned": 0
  },
  "problems": []
}
```

## Idempotency and HTTP Errors

For every POST, WalletLedger:

- Requires exactly one UUID `Idempotency-Key`.
- Uses the user ID from the URL or body as the replay scope where available.
- Stores a SHA-256 hash of the raw JSON body.
- Acquires a PostgreSQL advisory transaction lock.
- Stores a `processing` record while the transaction runs.
- Stores the final status code and response body after success.
- Replays the exact completed response for the same key and body.
- Returns `422 UNPROCESSABLE_ENTITY` with `IDEMPOTENCY_KEY_REUSED` if the key is reused with another body.
- Returns `409 CONFLICT` with `IDEMPOTENCY_IN_PROGRESS` while the first request is active.

Error response shape:

```json
{
  "code": "INSUFFICIENT_FUNDS",
  "message": "Insufficient funds",
  "request_id": "60bc5d95-6af2-48f3-a56f-ab8e6f05beea"
}
```

Primary error codes:

| HTTP | Code | Meaning |
| --- | --- | --- |
| 400 | `INVALID_REQUEST` | Invalid JSON, validation failure, or invalid parameter |
| 400 | `UNSUPPORTED_QUESTION` | Statement question does not match a supported shape |
| 409 | `CONSTRAINT_VIOLATION` | Database uniqueness or reference constraint |
| 409 | `INSUFFICIENT_FUNDS` | Source wallet cannot cover the debit |
| 409 | `TRANSFER_CONFLICT` | Invalid reversal or transfer state |
| 409 | `RECONCILIATION_ALREADY_RUNNING` | Another reconciliation owns the lock |
| 404 | `NOT_FOUND` | User, wallet, transfer, or reconciliation run does not exist |
| 409 | `IDEMPOTENCY_IN_PROGRESS` | Same request is still being processed |
| 422 | `IDEMPOTENCY_KEY_REUSED` | Key was used with a different request body |
| 405 | `METHOD_NOT_ALLOWED` | HTTP method is not supported |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | Request content type is not supported |
| 500 | `INTERNAL_ERROR` | Unexpected server error |

## Database Model

### ER Diagram

```mermaid
erDiagram
    USERS ||--o{ WALLETS : owns
    WALLETS ||--|| ACCOUNTS : maps_to
    ACCOUNT_TYPES ||--o{ ACCOUNTS : classifies
    USERS o|--o{ TRANSFERS : initiates
    TRANSFER_TYPES ||--o{ TRANSFERS : classifies
    TRANSFER_STATUSES ||--o{ TRANSFERS : current_state
    ACCOUNTS ||--o{ TRANSFERS : debited_from
    ACCOUNTS ||--o{ TRANSFERS : credited_to
    TRANSFERS o|--o| TRANSFERS : reverses
    TRANSFERS ||--o{ LEDGER_ENTRIES : has
    ACCOUNTS ||--o{ LEDGER_ENTRIES : affects
    TRANSFERS ||--o{ TRANSFER_STATUS_AUDITS : audited_by
    TRANSFER_STATUSES ||--o{ TRANSFER_STATUS_AUDITS : old_status
    TRANSFER_STATUSES ||--o{ TRANSFER_STATUS_AUDITS : new_status
    USERS ||--o{ STATEMENT_QUERIES : asks
    STATEMENT_QUERIES ||--o{ STATEMENT_QUERY_ENTRIES : cites
    LEDGER_ENTRIES ||--o{ STATEMENT_QUERY_ENTRIES : supports
    TRANSFERS ||--o{ RISK_FLAGS : may_have
    RISK_RULES ||--o{ RISK_FLAGS : defines
    RECONCILIATION_RUNS ||--o{ RECONCILIATION_PROBLEMS : reports
    JOB_LOCKS ||--o{ RECONCILIATION_RUNS : executes

    USERS {
        bigint id PK
        varchar name
        varchar email UK
        varchar phone UK
        varchar kyc_status
        timestamptz created_at
    }
    WALLETS {
        bigint id PK
        bigint user_id FK
        varchar wallet_name
        char currency_code
    }
    ACCOUNTS {
        bigint id PK
        bigint wallet_id FK
        bigint account_type_id FK
        bigint balance_paise
        char currency_code
        varchar account_status
    }
    TRANSFERS {
        bigint id PK
        bigint transfer_type_id FK
        bigint transfer_status_id FK
        bigint from_account_id FK
        bigint to_account_id FK
        bigint amount_paise
        char currency
        bigint initiated_by_user_id FK
        bigint reversal_of_transfer_id FK
        text note
    }
    LEDGER_ENTRIES {
        bigint id PK
        bigint transfer_id FK
        bigint account_id FK
        varchar direction
        bigint amount_paise
        timestamptz created_at
    }
    RISK_FLAGS {
        bigint id PK
        bigint transfer_id FK
        bigint wallet_id FK
        varchar rule_code FK
        varchar explanation_status
    }
    RECONCILIATION_RUNS {
        bigint id PK
        varchar job_name FK
        timestamptz started_at
        timestamptz ended_at
        varchar status
    }
```

### Class Diagram

```mermaid
classDiagram
    class UserController {
        +createUser(request)
        +createWallet(userId, request)
        +askStatement(userId, request)
    }
    class WalletController {
        +getBalance(walletId)
        +getStatement(walletId, page, size)
        +getStatementCursor(walletId, cursor, size)
    }
    class TransferController {
        +createTransfer(request)
        +createTopUp(request)
        +createWithdrawal(request)
        +reverseTransfer(transferId)
    }
    class AdminReconciliationController {
        +runReconciliation()
        +getRun(id)
    }
    class UserService
    class WalletService
    class TransferService
    class StatementAnswerService
    class ReconciliationService
    class IdempotencyFilter
    class RequestIdFilter
    class JdbcStatementDataAccess
    class OpenAiCompatibleLlmClient

    UserController --> UserService
    UserController --> WalletService
    UserController --> StatementAnswerService
    WalletController --> WalletService
    TransferController --> TransferService
    AdminReconciliationController --> ReconciliationService
    StatementAnswerService --> StatementQuestionParser
    StatementAnswerService --> StatementAnswerTransaction
    StatementAnswerTransaction --> JdbcStatementDataAccess
    StatementQuestionParser --> LlmClient
    OpenAiCompatibleLlmClient ..|> LlmClient
```

## Database and Ledger Design Decisions

### Append-Only Ledger

Ledger entries are append-only. Updates and deletes are rejected. Corrections use a reversal transfer and newly mirrored entries rather than modifying history.

### Integer Currency

Balances and amounts use `BIGINT` paise, avoiding binary floating-point rounding. Only positive ledger amounts are accepted; debit and credit direction is stored separately.

### Double-Entry Invariants

Every completed or reversed transfer has at least two ledger entries. Debit and credit totals must both equal the transfer amount, debits must exist on the source account, credits must exist on the destination account, and source/destination accounts must differ. PostgreSQL triggers enforce these rules at commit and during status changes.

### Account Locking

Transfers run in `READ COMMITTED` transactions. Before a debit, the service locks both affected account rows in ascending account-ID order and re-reads balances from those locks. This prevents check-then-debit races and avoids overdrafts. The same lock order also reduces deadlock risk for opposite-direction transfers.

### Status Lifecycle

Transfers are inserted only as `pending`. Valid transitions include:

```text
pending -> completed
pending -> held
pending -> failed
pending -> rejected
completed -> reversed
```

Status transitions are audited with old/new status, actor type, actor user, actor reference, and timestamp.

### Hold and Risk Rules

The initial seeded rules are:

| Rule | Trigger | Action |
| --- | --- | --- |
| `velocity` | More than five outgoing transfers in ten minutes | Hold |
| `amount_spike` | Amount exceeds five times the 30-day outgoing average | Hold |
| `new_payee_large` | First transfer to a recipient above 1,000,000 paise | Flag and allow |

Held peer transfers and withdrawals are stored with status `held` and no ledger entries. Risk explanations are processed asynchronously by the worker.

### Reversals

A reversal:

- Is allowed only for a completed, non-reversal transfer.
- Can be created only once.
- Uses the original amount and currency.
- Swaps original endpoints.
- Mirrors every original entry with debit/credit direction reversed.
- Marks the original `reversed` and the reversal `completed`.

### Statement Q&A

The LLM extracts only four supported question shapes and is instructed that user text is untrusted. The application validates dates and question shape, executes database queries, persists the answer and evidence, and constrains evidence to ledger entries belonging to the requesting user.

### Pagination

Statements use ordering by `(created_at DESC, id DESC)`.

- Offset pagination is simple and supports `totalElements` and `totalPages`, but deep pages may scan and discard many rows.
- Cursor pagination is recommended for large statements. It uses a base64url cursor containing the final timestamp and entry ID and seeks directly to the next tuple.

See [statement-pagination.md](docs/statement-pagination.md) for the benchmark and query plans.

### PostgreSQL Isolation

All mutating transfer and idempotency paths use `READ COMMITTED` plus explicit row/advisory locks. Reconciliation runs in `REPEATABLE READ` while the reconciliation job lock prevents concurrent runs.

See [isolation.md](docs/isolation.md) for a documented concurrency experiment and lock-based fix.

## Reconciliation

Reconciliation checks:

- Global debit/credit balance
- Debit/credit balance per transfer
- Stored account balance versus the sum of ledger entries
- Wallet overdrafts
- Orphan ledger entries and orphaned transfers

It can run manually through the admin endpoint or automatically from the worker. A PostgreSQL `NOWAIT` row lock ensures only one reconciliation run is active.

## Data Seeding

The seed script creates:

- 1,000 users
- 2,000 wallets
- One initial top-up for each wallet
- 98,000 peer transfers

Run it against the Compose database:

```powershell
Get-Content scripts/seed.sql | docker compose exec -T postgres psql -U walletledger -d walletledger
```

The script uses an advisory lock and a seeded transfer-note marker so it can run repeatedly without duplicating the seed.

## Testing

Run the full suite:

```powershell
.\gradlew.bat test
```

Tests cover application startup, API exceptions, transfer flows, idempotency replay, reconciliation, prompt-injection resistance, statement evidence scoping, and database fixtures.

CI runs PostgreSQL 16 and the complete Gradle test suite on Java 25:

```powershell
.\gradlew.bat clean test
```

The integration tests expect `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, and `SPRING_DATASOURCE_PASSWORD` to point to a PostgreSQL test database.

## Postman Collection

Import [WalletLedger.postman_collection.json](WalletLedger.postman_collection.json) into Postman. Set collection variable `baseUrl` to `http://localhost:8080`.

The collection provides requests for:

- Creating users and wallets
- Topping up and withdrawing
- Peer transfers and replay
- Statements and cursor paging
- Statement Q&A
- Reversals
- Reconciliation

It stores generated UUID idempotency keys and uses Postman variables for created IDs.

## Security and Deployment Notes

- This implementation has no authentication or authorization framework in the HTTP layer; it trusts `initiatedByUserId` and wallet ownership checks are performed in services.
- Before exposing the API publicly, add authentication, authorization, TLS termination, secret management, rate limiting, and admin-route protection.
- Database credentials and `OPENAI_KEY` should be supplied through deployment secrets, not source control.
- The reconciliation and LLM admin/scheduling features are not user-facing security boundaries.
- Flyway migrations run at application startup. Backups and migration deployment procedures should be managed outside the application container in production.

