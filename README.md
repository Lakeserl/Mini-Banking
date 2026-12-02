# Mini-Banking — Event-Sourced Core Wallet, Transfer Saga & Double-Entry Ledger

> A production-oriented banking ledger engineered in **Java 21** and **Spring Boot 4**, backed by **PostgreSQL 16**, **Apache Kafka (KRaft)**, and **Flyway**.  
> Built around one strict invariant: **money cannot be created, lost, or double-spent — even across process crashes, network timeouts, duplicate client retries, or partial failures.**

Most CRUD wallet demos break the moment two transfers hit the same row concurrently, a bank gateway times out after debiting an account, or a client retries a timed-out `POST /transfers`. Mini-Banking replaces mutable balance rows on the write path with an **append-only Event Store**, **Transactional Outbox**, **orchestrated Sagas with automatic compensation**, **double-entry bookkeeping**, and **multi-layer reconciliation**.

---

## 1. System Architecture — Why Write & Read Paths Are Physically Separated

![Mini-Banking System Architecture](mini-bankine-fe/public/diagrams/system-architecture.svg)

### How the topology works
1. **Perimeter & Idempotency Gate (`API & Idempotency`)**  
   Every incoming request enters through Spring Security (`STATELESS` JWT verification via Keycloak/OIDC JWKS in `prod` or HMAC in `dev`) and passes `IdempotencyFilter` before reaching any money-moving handler.
2. **Command & Saga Core (Write Side)**  
   Commands (`Wallet`, `Deposit`, `Withdrawal`, `TransferSagaOrchestrator`) never mutate read tables directly. They validate domain invariants, acquire optimistic locks (`version`), and append immutable domain events + outbox records into **PostgreSQL 16** within a single ACID transaction.
3. **Zero-Drop Event Propagation (`PostgreSQL 16 → Kafka → Projectors`)**  
   Instead of dual-writing to Postgres and Kafka (which risks silent drift if Kafka is unreachable), `OutboxRelay` polls unpublished rows from `outbox` and publishes them to **Apache Kafka (KRaft)**. Dedicated consumers (`LedgerProjector`, `BalanceProjector`, `TransactionHistoryProjector`) asynchronously project read views and double-entry ledger rows.
4. **Reconciliation Safety Net (`Reconciliation`)**  
   Scheduled jobs continuously cross-check the Event Store against Double-Entry Ledger entries, CQRS read models, and external Bank Gateway records—automatically settling `PENDING` timeouts or raising deduplicated `reconciliation_issues` alerts.

---

## 2. Data Model & Financial Integrity (`Flyway V1–V11`)

![Mini-Banking Entity Relationship Diagram](mini-bankine-fe/public/diagrams/erd.svg)

### Why these 13 tables exist
- **Immutable Audit Trail (`events` & `snapshots`):**  
  `events` is protected at the database level by PostgreSQL triggers (`events_reject_mutation()`), blocking `UPDATE`, `DELETE`, and `TRUNCATE`. Every `snapshots` cache row carries a SHA-256 `state_hash` (`V2`); if a snapshot fails integrity verification on load, `WalletRepository` automatically discards it and replays the full event stream.
- **Uniqueness & Fencing Guards (`deposit_bank_references`, `idempotency_keys`, `transfer_saga_state`):**
  - `deposit_bank_references` enforces a global case-insensitive unique index `uq_deposit_bank_reference_upper` so the same bank reference can never credit two deposits.
  - `transfer_saga_state` enforces `uq_transfer_active_refund` so only one active refund can exist per original transfer.
  - `idempotency_keys` stores `request_hash` (`CHAR(64)`) and a fencing `lease_token` (`UUID`) so stale crashed workers cannot overwrite newer retries.
- **Double-Entry Bookkeeping (`ledger_entries`):**  
  Every monetary movement emits a balanced `DEBIT` and `CREDIT` pair constrained by `uq_ledger_event_entry_type (event_id, entry_type)`. Cross-wallet transfers route through an explicit `TRANSFER_CLEARING` account (`account_type = 'CLEARING'`), making in-flight money auditable down to the penny (`SUM(DEBIT) == SUM(CREDIT)`).

---

## 3. Transfer Saga & Crash-Safe Idempotency

![Transfer Saga Cross-Functional Swimlane](mini-bankine-fe/public/diagrams/sequence-transfer-saga.svg)

### Execution & failure-handling mechanics
1. **Lease Fencing & Contention Shedding (`IdempotencyFilter` + `IdempotencyService`):**  
   When `POST /api/transfers` arrives with an `Idempotency-Key`, `IdempotencyService.begin()` computes the SHA-256 payload hash and claims an `IN_PROGRESS` lease with a unique `lease_token`.
   - Same key + different payload → `422 IDEMPOTENCY_KEY_CONFLICT`.
   - Concurrent in-flight duplicate → `409 IDEMPOTENCY_IN_PROGRESS`.
   - Lock contention during stale lease reclaim → `IdempotencyFilter` returns **`503 Service Unavailable`** with **`Retry-After: 1`** so clients back off cleanly without exhausting connection pools.
   - Any `4xx`/`5xx` validation or authorization rejection automatically releases the lease so the key is never permanently wedged.
2. **2-Step Saga with Clearing Account (`TransferSagaOrchestrator`):**  
   - **Step 1 (Debit):** Debits `source_wallet_id` into `TRANSFER_CLEARING` and persists `transfer_saga_state` (`DEBITED`).
   - **Step 2 (`ALT` branch):**
     - *Happy path:* Credits `dest_wallet_id` from `TRANSFER_CLEARING`, marks the saga `COMPLETED`, and returns **`200 OK`**.
     - *Failure / destination locked / max retries:* Transitions the saga to `REVERSING`, executes compensating credit back to `source_wallet_id` (`REVERSED`), or returns **`202 Accepted` (`PENDING`)** while `SagaRecoveryScheduler` resumes recovery in the background.
3. **Idempotent Projections (`processed_events`):**  
   Kafka consumers wrap projection updates and `INSERT INTO processed_events (consumer_group, event_id) ON CONFLICT DO NOTHING` in one transaction, making at-least-once Kafka delivery effectively **exactly-once** on read models.

---

## 4. Cash-In / Cash-Out & Reconciliation Recovery

![Cash-In / Cash-Out Decision Flowchart](mini-bankine-fe/public/diagrams/sequence-cash-in-out.svg)

### Never hold a database transaction across an external network call
Holding a PostgreSQL transaction open while calling an external payment gateway exhausts HikariCP pools under latency spikes. Mini-Banking enforces a strict **Persist-First** boundary (`DepositCommandHandler` and `WithdrawalCommandHandler` intentionally have **no** `@Transactional` around bank calls):
1. **Persist-First (`PERSIST + GUARD`):**  
   - *Deposits* claim the bank reference in `deposit_bank_references` and append `DepositRequested` before contacting the bank.
   - *Withdrawals* append `WithdrawalRequested` and debit the wallet first (if funds are insufficient or the wallet is locked, the withdrawal fails cleanly without ever calling the bank).
2. **External Bank Call (`VERIFY / PAYOUT`):**  
   Executes outside the wallet transaction (`PostgresMockBankGateway` uses `PROPAGATION_REQUIRES_NEW` and freezes terminal `SUCCESS`/`REJECTED` rows with `WHERE status = 'TIMEOUT'`).
3. **Timeout & Background Settlement (`202 PENDING → Recon Scheduler`):**  
   - If the bank responds `SUCCESS`, the deposit credits even if the wallet was locked mid-flight (`Wallet.creditSettlement` allows `ACTIVE` and `LOCKED` wallets so confirmed user funds are never stranded), returning `200 CONFIRMED`.
   - If the bank times out (`TIMEOUT`), the API returns **`202 Accepted` (`PENDING`)** and marks the idempotency record `PENDING`. Every 5 minutes, `BankReconciliationService` queries `findTransaction` / `findPayout` to automatically settle late confirmations or compensate failed withdrawals.

---

## 5. Security & Production Readiness

Security controls are enforced across four concrete layers rather than relying on controller-level checks alone:

| Layer | Control Implemented | Source / Evidence |
| :--- | :--- | :--- |
| **Authentication (Prod)** | OIDC/Keycloak JWT signature + strict `aud` claim validation (`PROD_JWT_AUDIENCES`); `dev-auth` disabled by profile & property guard | [application-prod.yaml](mini-banking/src/main/resources/application-prod.yaml), [ProdJwtAudienceSecurityTest.java](mini-banking/src/test/java/com/lakeserl/mini_banking/shared/security/ProdJwtAudienceSecurityTest.java) |
| **URL-Level RBAC** | `/api/admin/**`, `/api/reports/**`, `/api/mock-bank/**` locked to `ROLE_ADMIN` in `SecurityConfig` *before* `@Valid` binding; custom `AccessDeniedHandler` returns consistent JSON `403` | [SecurityConfig.java](mini-banking/src/main/java/com/lakeserl/mini_banking/shared/security/SecurityConfig.java) |
| **PII & Secret Hygiene** | Raw bank accounts are never persisted or logged: masked (`****1234`) + HMAC-SHA256 hashed with a `>= 32`-byte pepper (`WITHDRAWAL_ACCOUNT_HASH_PEPPER`); structured `ADMIN_AUDIT` logs record `adminId`, `walletId`, `ownerId` with zero balance/PII | [WalletQueryController.java](mini-banking/src/main/java/com/lakeserl/mini_banking/query/api/WalletQueryController.java), [Withdrawal.java](mini-banking/src/main/java/com/lakeserl/mini_banking/withdrawal/domain/Withdrawal.java) |
| **Least-Privilege DB & CI/CD** | `mb_prod_app` is denied DDL & `flyway_schema_history` access; `ci-backup.sh` verifies DB initialization before stopping `app` and restarts the container on backup failure; `ci-migrate.sh` stays fail-closed on migration error | [.gitlab-ci.yml](.gitlab-ci.yml), [scripts/ci-backup.sh](scripts/ci-backup.sh), [scripts/ci-migrate.sh](scripts/ci-migrate.sh) |

---

## 6. Verification & Local Quickstart

The repository includes automated unit, property-based (`jqwik` — 10,000+ randomized operation sequences for wallet invariants and double-entry ledger balance), real **PostgreSQL 16 Testcontainers**, **EmbeddedKafka**, MockMvc security tests, and bash CI harness tests:

- **Backend Suite:** `507+` tests passing (`0` failures, `0` skipped)
- **CI/CD & Compose Harness:** `15` script tests passing + dev/prod `docker compose config -q` validation

### Run locally
```bash
# 1. Start PostgreSQL 16 + Kafka (KRaft) in dev mode
cp .env.example .env
docker compose -f docker-compose.dev.yml up -d postgres kafka

# 2. Run the full Maven test suite (requires Java 21 & Docker for Testcontainers)
./mini-banking/mvnw -f mini-banking/pom.xml clean test

# 3. Validate CI/CD backup, migration, deploy, rollback, and GitHub status scripts
bash scripts/test-ci-scripts.sh
```