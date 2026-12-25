# ledger-sync

Simplify Money **Software Engineer/Intern (Backend, Java)** take-home — completed implementation.

Turns raw bank SMS and alert emails into a deduplicated, categorized, balance-reconciled ledger backed by both H2 SQL (legacy) and a single-table DynamoDB document store.

> Detailed write-ups:
> - [Implementation Plan](docs/IMPLEMENTATION_PLAN.md)
> - [Incident Note (`INC-2026-09-11`)](docs/INCIDENT_NOTE.md)
> - [Decision Log, Document Model, AI Disclosure & Walkthrough Prep](docs/APPROACH.md)
> - [Testing & Verification Report](docs/TESTING.md)
> - [Final Submission Checklist](docs/FINAL_SUBMISSION_CHECKLIST.md)

---

## Quick Start (< 5 minutes)

Prerequisites: **JDK 17+** (tested on JDK 26 targeting `--release 17`). Docker is only needed for live DynamoDB Local.

```bash
# 1. Dependency-free smoke check (compiles with javac alone, no network/DB)
./verify.sh

# 2. Full JUnit 5 test suite (36 tests, including DynamoDB wire test)
./gradlew test

# 3. SQL pipeline & report generation
./gradlew run --args="migrate"
./gradlew run --args="ingest fixtures/corpus-a.jsonl"
./gradlew run --args="report submission/"

# 4. Start DynamoDB Local (requires Docker) and run backfill + consistency check
docker compose up -d
./gradlew run --args="backfill --dynamodb"
./gradlew run --args="check-consistency --dynamodb"

# Offline equivalents (no Docker required)
./gradlew run --args="backfill --in-memory"
./gradlew run --args="check-consistency --in-memory"

# 5. 100,000-transaction document model benchmark
./gradlew run --args="benchmark 100000"
```

---

## Corpus-A Results & Honest Reconciliation Note

Output written by `./gradlew run --args="report submission/"`:
- `submission/ledger.json` — 256 deduplicated transactions (all IST `+05:30`, 2dp positive amounts, sorted `source_message_ids`)
- `submission/summary.json` — per-account `spend`, `income`, `micro_count`, `micro_total`, `transferred_out`, `transferred_in`
- `submission/reconciliation.json` — 1 balance discrepancy on account `**4821`

| Account | Metric | Produced | `corpus-a-totals.json` | Diff |
|---|---|---:|---:|---:|
| **9075** | Transactions | 91 | 91 | 0 |
| **9075** | `spend` | 39058.11 | 39058.11 | **0.00** |
| **9075** | `income` | 41450.33 | 41450.33 | **0.00** |
| **9075** | `micro_count` / `micro_total` | 45 / 2086.34 | 45 / 2086.34 | **0 / 0.00** |
| **9075** | `transferred_out` / `transferred_in` | 6000.00 / 25000.00 | 6000.00 / 25000.00 | **0.00 / 0.00** |
| **9075** | Closing balance | 51210.63 | 51210.63 | **0.00** |
| **4821** | Transactions | 145 | 146 | -1 (missing msg) |
| **4821** | `spend` | 79568.38 | 87068.38 | **-7500.00** |
| **4821** | `income` | 101340.83 | 101340.83 | **0.00** |
| **4821** | `micro_count` / `micro_total` | 52 / 2357.51 | 52 / 2357.51 | **0 / 0.00** |
| **4821** | `transferred_out` / `transferred_in` | 25000.00 / 6000.00 | 25000.00 / 6000.00 | **0.00 / 0.00** |
| **3310** (card) | Transactions | 20 | 20 (implied) | 0 |

**Why `4821` differs by ₹7,500.00:** No message in `fixtures/corpus-a.jsonl` evidences a ₹7,500.00 debit. Between `2026-07-29T11:53:00+05:30` (`Avl Bal 36054.05`) and `2026-07-29T17:06:00+05:30` (`DEBIT 75.00`, `Avl Bal 28479.05`), the bank balance dropped by an unaccounted **₹7,500.00**. Rather than fabricating a transaction, `ledger.json` remains strictly faithful to the source messages and `reconciliation.json` reports the exact discrepancy.

---

## Document Model (DynamoDB Single-Table) & 100,000-Transaction Numbers

Table `ledger_sync` with partition key `PK` (S) and sort key `SK` (S). Zero GSIs required. Monetary amounts are stored as exact 2-decimal Strings. `DynamoDbDocumentStore` writes `TXN` + `TOTALS` + `MSG_REF` atomically via `TransactWriteItems`, reads with `ConsistentRead: true`, and paginates `Query` results via `LastEvaluatedKey` (verified over HTTP by `DynamoDbDocumentStoreWireTest`).

`docker-compose.yml` uses `amazon/dynamodb-local:2.5.2` with `user: root` (avoiding SQLite volume permission errors) and a healthcheck asserting HTTP `400` on bare `GET /`.

| Entity | `PK` | `SK` | Served Query |
|---|---|---|---|
| Transaction | `ACCT#<last4>#MONTH#<YYYY-MM>` | `TXN#<occurredAtIsoIST>#<txnKey>` | Q1 (`ScanIndexForward=false`) |
| Account Totals | `ACCT#<last4>#TOTALS` | `SUMMARY` | Q2 (`GetItem`) |
| Message Ref | `MSG#<messageId>` | `TXN` | Q3 (`GetItem`, denormalized snapshot) |

**Examined vs Returned at 100,000 transactions (200,004 total items across 4 accounts):**

> Measured via `InMemoryDocumentStore` simulating the exact single-table `PK`/`SK` model because Docker is not installed on this host. Run `./gradlew run --args="backfill --dynamodb"` against `docker compose up -d` on a Docker host to verify wire-level `ScannedCount`/`Count`.

| Query | Examined | Returned |
|---|---:|---:|
| **Q1** `forAccountMonth("4821", 2025-06)` | **1,080** | **1,080** |
| **Q2** `categoryTotals("4821")` | **1** | **1** |
| **Q3** `byMessageId("m-bench-50000")` | **1** | **1** |

---

## Incident Summary (`INC-2026-09-11`)

Whole-rupee amounts (`Rs.5`, `INR 18,000`, `INR20`) failed `Amounts.AMOUNT` (`\.[0-9]{2}` required) at `Amounts.java:18` and silently fell through to `Avl Bal` (`Rs.92,213.10`). In `corpus-a.jsonl`, **38 SMS messages / 24 unique transactions** (+ 2 emails) were affected. Fixed with optional decimal matching, balance-clause stripping, anchored capture groups in all parsers, and regression tests. Full 5-line channel note and RCA: [docs/INCIDENT_NOTE.md](docs/INCIDENT_NOTE.md).

---

## Architecture

```
src/main/java/in/simplifymoney/ledgersync/
  model/    RawMessage, NormalizedTxn (frozen), Category (frozen), Direction
  json/     dependency-free BigDecimal-safe JSON reader/writer
  parse/    Amounts, Dates, HdfcSmsParser, IciciSmsParser, EmailParser, Parsers
  ingest/   TxnKey, LedgerRecord, TransactionCategorizer, IngestService
  report/   Reports (ledger.json, summary.json, reconciliation.json)
  store/    LedgerStore, SqlLedgerStore, InMemoryLedgerStore, DocumentStore,
            SingleTableDocumentModel, InspectableDocumentStore,
            DynamoDbDocumentStore, InMemoryDocumentStore,
            Backfill, ConsistencyChecker, DocumentStoreBenchmark
  App.java  migrate | ingest | report | backfill | check-consistency | benchmark
```

## Key Rules Respected

- `model/NormalizedTxn.java`, `model/Category.java`, and `src/test/.../NormalizedTxnContractTest.java` are **unmodified**.
- `db/migration/V2__seed.sql` is **unmodified** (legacy dirty rows preserved for `Backfill` and `ConsistencyChecker`).
- `db/migration/V1__initial.sql` line 3 was updated from `IDENTITY PRIMARY KEY` to `BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY` to fix an inherited H2 2.2.224 `MODE=PostgreSQL` migration failure.
- Pure JDK compilation (`./verify.sh`) remains intact; `DynamoDbDocumentStore` uses JDK 17 `HttpClient` + SigV4 against DynamoDB's `2012-08-10` JSON API.
- Manual deliverables (Task 0, Task 1 Track teardown, walkthrough video, CV, submission email) are tracked honestly in [docs/FINAL_SUBMISSION_CHECKLIST.md](docs/FINAL_SUBMISSION_CHECKLIST.md).
