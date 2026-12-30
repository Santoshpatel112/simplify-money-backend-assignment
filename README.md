# ledger-sync

Simplify Money **Software Engineer/Intern (Backend, Java)** take-home assignment.

Converts raw bank SMS and alert emails into a **deduplicated, categorized, balance-reconciled financial ledger** backed by both legacy H2 SQL and a **single-table DynamoDB document store** — while keeping `./verify.sh` pure JDK 17 with zero external runtime dependencies.

**Status:** All backend code tasks complete · **39/39 JUnit 5 tests passing** · `./verify.sh` passing · Live DynamoDB Local verified (backfill, consistency check & 100k benchmark) · `submission/*.json` committed · Frozen files & `V2__seed.sql` untouched

---

## Documentation Index

```text
docs/
├── IMPLEMENTATION_PLAN.md      # Requirements matrix, edge cases & task status
├── APPROACH.md                 # 10-entry decision log, corpus discoveries, AI disclosure & video prep
├── INCIDENT_NOTE.md            # 5-line #incidents note + full INC-2026-09-11 RCA & blast radius
├── TESTING.md                  # Actual commands run, JUnit breakdown & verification results
├── TASK0_COMMON_ASSIGNMENT.md  # Task 0 one-pager template (app profile, 3 referrals, feedback, socials)
├── TASK1_TRACK_TEARDOWN.md     # Task 1 Track & Kuber.AI teardown template (1-2 pages)
└── FINAL_SUBMISSION_CHECKLIST.md # Every requirement marked Completed / Needs manual action
```

---

## Quick Start (< 5 minutes)

**Prerequisites:** JDK 17+ (tested on JDK 26 targeting `--release 17`). Docker is only required for live `amazon/dynamodb-local`.

```bash
# 1. Dependency-free smoke check (compiles with javac alone — no network, no DB)
./verify.sh

# 2. Full JUnit 5 test suite (39 tests, including real HTTP DynamoDB wire test & hostile parser tests)
./gradlew test

# 3. Migrate SQL, ingest corpus-a (idempotent), generate the 3 JSON deliverables
./gradlew run --args="migrate"
./gradlew run --args="ingest fixtures/corpus-a.jsonl"
./gradlew run --args="report submission/"

# 4. Run Backfill & ConsistencyChecker against DynamoDB Local (requires Docker)
docker compose up -d
./gradlew run --args="backfill --dynamodb"
./gradlew run --args="check-consistency --dynamodb"

# Offline equivalents (no Docker needed — same single-table PK/SK model)
./gradlew run --args="backfill --in-memory"
./gradlew run --args="check-consistency --in-memory"

# 5. 100,000-transaction document model benchmark (live DynamoDB Local or in-memory)
./gradlew run --args="benchmark 100000 --dynamodb"
./gradlew run --args="benchmark 100000"
```

### Environment Variables (optional for AWS / custom endpoint)
| Variable | Default | Purpose |
|---|---|---|
| `DYNAMODB_ENDPOINT` | `http://localhost:8000` | DynamoDB Local or AWS endpoint |
| `DYNAMODB_TABLE` | `ledger_sync` | Single-table name |
| `AWS_REGION` | `ap-south-1` | SigV4 signing region |
| `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` | `local` / `local` | Dummy defaults for DynamoDB Local only |

---

## Corpus-A Results & Honest Reconciliation

Generated reproducibly into `submission/` by `./gradlew run --args="report submission/"` from **522 raw messages** (`256` unique transactions, `41` non-transaction/hostile messages skipped):

| Account | Metric | Produced | `corpus-a-totals.json` | Diff |
|---|---|---:|---:|---:|
| **9075** | Transactions | 91 | 91 | `0` |
| **9075** | `spend` | 39058.11 | 39058.11 | **`0.00`** |
| **9075** | `income` | 41450.33 | 41450.33 | **`0.00`** |
| **9075** | `micro_count` / `micro_total` | 45 / 2086.34 | 45 / 2086.34 | **`0 / 0.00`** |
| **9075** | `transferred_out` / `transferred_in` | 6000.00 / 25000.00 | 6000.00 / 25000.00 | **`0.00 / 0.00`** |
| **9075** | Closing balance | 51210.63 | 51210.63 | **`0.00`** |
| **4821** | Transactions | 145 | 146 | `-1` *(missing alert)* |
| **4821** | `spend` | 79568.38 | 87068.38 | **`-7500.00`** |
| **4821** | `income` | 101340.83 | 101340.83 | **`0.00`** |
| **4821** | `micro_count` / `micro_total` | 52 / 2357.51 | 52 / 2357.51 | **`0 / 0.00`** |
| **4821** | `transferred_out` / `transferred_in` | 25000.00 / 6000.00 | 25000.00 / 6000.00 | **`0.00 / 0.00`** |
| **3310** *(card)* | Transactions | 20 | 20 *(implied)* | `0` |

> **Why `**4821` differs by ₹7,500.00:** No message anywhere in `fixtures/corpus-a.jsonl` mentions ₹7,500.00. Between `2026-07-29T11:53:00+05:30` (`Avl Bal 36054.05`) and `2026-07-29T17:06:00+05:30` (`DEBIT 75.00`, `Avl Bal 28479.05`), the bank balance dropped by an unaccounted **₹7,500.00**. Rather than fabricating a synthetic row, `submission/ledger.json` stays faithful to the raw evidence and `submission/reconciliation.json` surfaces the exact discrepancy.

### Output Files
- `submission/ledger.json` — 256 deduplicated transactions (IST `+05:30` ISO-8601, positive 2dp `amount`, sorted `source_message_ids`).
- `submission/summary.json` — per-account totals (`spend` excludes `MICRO` and `TRANSFER`; `income` excludes `TRANSFER`).
- `submission/reconciliation.json` — chronological balance-chain discrepancies for savings accounts (excludes credit card `Avl Limit` quotes).

---

## Incident Fix — `INC-2026-09-11`

Full RCA and blast radius table: [docs/INCIDENT_NOTE.md](docs/INCIDENT_NOTE.md).

1. **What broke:** Whole-rupee transactions (e.g., `Rs.5` water can) recorded the bank's stated available balance (`Rs.92,213.10`) as the transaction amount, causing `ledger.balance.divergence` (`-1,254,130.19` on `**4821`).
2. **Root cause:** `src/main/java/in/simplifymoney/ledgersync/parse/Amounts.java:18` required two decimal digits (`\.[0-9]{2}`), so integer amounts failed to match and `Matcher.find()` silently fell through to `Avl Bal`.
3. **Who was affected (blast radius):** Any message whose transaction amount lacked `.XX` before a decimal balance; in `corpus-a.jsonl`, **40 raw messages covering 25 unique transactions** — **38 SMS** across **24 unique transactions** (`13` on `**4821`, `11` on `**9075`, `0` on `x3310`) silently captured `Avl Bal`, plus **2 emails** (`m-00002-69e4cd` on `**4821`, `m-00043-4add25` on `**9075`) that would have returned `null` (1 additional touched transaction on `**4821`).
4. **How it was found & fixed:** Reproduced with `./verify.sh` (`**4821` derived `-1,213,003.85` vs bank `41,126.34`, diff `-1,254,130.19`); made decimals optional (`(?:\.[0-9]{1,2})?(?![0-9]|\.[0-9])`), stripped trailing balance clauses in `Amounts.first()`, and switched parsers to anchored capture groups.
5. **Why it cannot recur:** Added regression tests in `AmountsTest` and `ParsersTest` (all existing tests stayed green only because they used `.50`, `.33`, `.00`), plus chronological balance-chain reconciliation in `Reports.reconciliationFromRecords` to alert on unexplained jumps immediately.

---

## Document Store (DynamoDB Single-Table)

**Why DynamoDB:** Preferred by the specification, zero GSIs needed, and predictable O(1)/O(k) access patterns. `DynamoDbDocumentStore` speaks DynamoDB's `2012-08-10` JSON wire protocol using JDK 17 `HttpClient` + AWS SigV4 (no extra SDK jars, so `./verify.sh` stays dependency-free).

**Guarantees:**
- Exact monetary amounts stored as 2-decimal Strings (`"2499.50"`).
- Atomic multi-item writes via `TransactWriteItems` (≤ 100 items) with idempotent write-skip.
- `ConsistentRead: true` and `LastEvaluatedKey` pagination on `forAccountMonth`.
- `docker-compose.yml` uses `amazon/dynamodb-local:2.5.2` with `user: root` and a healthcheck asserting HTTP `400` on bare `GET /`.

### Table Schema (`ledger_sync` — `PK` String, `SK` String)
| Entity | `PK` | `SK` | Serves |
|---|---|---|---|
| Transaction | `ACCT#<last4>#MONTH#<YYYY-MM>` | `TXN#<occurredAtIsoIST>#<txnKey>` | **Q1** (`ScanIndexForward = false`) |
| Category Totals | `ACCT#<last4>#TOTALS` | `SUMMARY` | **Q2** (`GetItem`, pre-aggregated) |
| Message Ref | `MSG#<messageId>` | `TXN` | **Q3** (`GetItem`, denormalized snapshot) |

### Examined vs Returned at 100,000 Transactions (200,004 total items across 4 accounts)

Measured live against **DynamoDB Local (`Version 3.3.2`, `http://localhost:8000`, table `ledger_sync_bench`)** via `./gradlew run --args="benchmark 100000 --dynamodb"` (real wire-level `ScannedCount` and `Count`; identical numbers also reproduced via `InMemoryDocumentStore`):

| Query | Access Pattern | `ScannedCount` (Examined) | `Count` (Returned) | Complexity |
|---|---|---:|---:|---|
| **Q1** `forAccountMonth("4821", 2025-06)` | Partition `Query`, reverse `SK` | **1,080** | **1,080** | O(k in month) |
| **Q2** `categoryTotals("4821")` | Single `GetItem` | **1** | **1** | O(1) |
| **Q3** `byMessageId("m-bench-50000")` | Single `GetItem` | **1** | **1** | O(1) |

### Backfill & ConsistencyChecker
- **`Backfill`:** Reads all SQL rows (including dirty legacy duplicates in `V2__seed.sql`), canonicalizes by `TxnKey`, merges sorted `sourceMessageIds`, skips already-synced items on retry after partial failure, and reports `Result(read, written, skipped)`. Verified live against DynamoDB Local (`read=271, written=266, skipped=5` on first run; `written=0, skipped=271` on second run).
- **`ConsistencyChecker`:** Deeply compares canonicalized SQL vs `DocumentStore` across **9 tamper modes** — missing txns, extra/phantom txns (including phantom accounts), altered amount, direction, category, merchant, `source_message_ids`, corrupted `categoryTotals`, missing/tampered `byMessageId` refs, and orphan `MSG_REF` items. Verified live against DynamoDB Local (`divergences: 0`).

---

## Architecture

```text
ledger-sync-seed/
├── docker-compose.yml              # amazon/dynamodb-local:2.5.2 (port 8000, HTTP 400 healthcheck)
├── verify.sh                       # Executable pure-JDK smoke check (no network, no DB)
├── db/migration/
│   ├── V1__initial.sql             # Fixed IDENTITY -> BIGINT GENERATED BY DEFAULT AS IDENTITY (H2 2.2)
│   ├── V2__seed.sql                # Unmodified legacy dirty rows for Backfill/ConsistencyChecker
│   └── V3__provenance_and_balances.sql # Adds balance_after, balance_kind, txn_key, origin
├── fixtures/
│   ├── corpus-a.jsonl              # 522 raw bank SMS & email messages
│   └── corpus-a-totals.json        # Checkpoint totals
├── submission/                     # Generated by `report submission/` (committed)
│   ├── ledger.json
│   ├── summary.json
│   └── reconciliation.json
├── docs/                           # Implementation plan, approach, incident note, testing, checklist
└── src/
    ├── main/java/in/simplifymoney/ledgersync/
    │   ├── model/                  # RawMessage, NormalizedTxn (frozen), Category (frozen), Direction
    │   ├── json/                   # BigDecimal-safe zero-dep JSON reader/writer
    │   ├── parse/                  # Amounts, Dates, HdfcSmsParser, IciciSmsParser, EmailParser, Parsers
    │   ├── ingest/                 # TxnKey, LedgerRecord, TransactionCategorizer, IngestService
    │   ├── report/                 # Reports (ledger, summary, reconciliation)
    │   ├── store/                  # SqlLedgerStore, InMemoryLedgerStore, DocumentStore,
    │   │                           # SingleTableDocumentModel, InspectableDocumentStore,
    │   │                           # DynamoDbDocumentStore, InMemoryDocumentStore,
    │   │                           # Backfill, ConsistencyChecker, DocumentStoreBenchmark
    │   ├── App.java                # migrate | ingest | report | backfill | check-consistency | benchmark
    │   └── SelfCheck.java          # Pure-JDK verification runner
    └── test/java/in/simplifymoney/ledgersync/
        ├── AmountsTest.java                # 10 tests (incl. INC-2026-09-11 regressions)
        ├── NormalizedTxnContractTest.java  # 6 tests (frozen, unmodified)
        ├── ParsersTest.java                # 7 tests (formats, UTC->IST, noise/phishing)
        ├── IngestAndReportsTest.java       # 7 tests (corpus-a, idempotency, transfers, reconciliation)
        ├── DocumentStoreTest.java          # 2 tests (Q1/Q2/Q3, 10k benchmark)
        ├── DynamoDbDocumentStoreWireTest.java # 1 test (SigV4, TransactWriteItems, pagination)
        └── SqlBackfillAndConsistencyTest.java # 3 tests (provenance, crash recovery, 8 tamper modes)
```

---

## Key Rules, Tests & Open Items

- **Frozen contract verified:** `NormalizedTxn.java`, `Category.java`, `NormalizedTxnContractTest.java`, and `db/migration/V2__seed.sql` have **0 lines modified**.
- **Tests executed:** `./gradlew test --rerun-tasks` → **39/39 passed, 0 failed, 0 skipped**; double-ingest idempotency confirmed (`transactionsWritten=0` on second run); live DynamoDB Local `backfill --dynamodb`, `check-consistency --dynamodb` (`divergences: 0`), and `benchmark 100000 --dynamodb` (`1,080/1,080`, `1/1`, `1/1`) all verified. Full logs: [docs/TESTING.md](docs/TESTING.md).
- **Decisions, corpus discoveries & AI disclosure:** [docs/APPROACH.md](docs/APPROACH.md) (10-entry decision log, concrete `UPI/` → `\bUPI\b` AI catch, walkthrough video prep checklist).
- **Unfinished / manual items:**
  - `docker compose up -d` wrapper test on a Docker-enabled host (Docker CLI is not installed on this Mac; DynamoDB Local `3.3.2` JAR was run directly on port `8000` to verify the live wire protocol, backfill, consistency checker, and 100k benchmark).
  - Task 0 (app download, 3 referrals, feedback one-pager + screenshots, social follows) — template ready in [docs/TASK0_COMMON_ASSIGNMENT.md](docs/TASK0_COMMON_ASSIGNMENT.md).
  - Task 1 (Track & Kuber.AI teardown with screenshots) — template ready in [docs/TASK1_TRACK_TEARDOWN.md](docs/TASK1_TRACK_TEARDOWN.md).
  - Walkthrough video (≤ 5 min), updated CV, and submission email to `talent.acquisition@simplifymoney.in`. See [docs/FINAL_SUBMISSION_CHECKLIST.md](docs/FINAL_SUBMISSION_CHECKLIST.md).
