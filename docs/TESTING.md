# Testing & Verification Report

All results below were actually executed in this workspace on 2026-12-25.

## 1. Test Commands Executed

| Command | Result | Details |
|---|---|---|
| `bash verify.sh` (baseline, before edits — prior to `chmod +x`) | Exit 0 | 323 txns written (expected 257), `**4821` diff `-1254130.19` (reproduced `INC-2026-09-11`) |
| `./gradlew test` (baseline, before edits) | Exit 0 | Baseline tests passed (masking integer-rupee bug) |
| `./gradlew test --rerun-tasks` (after SQL/doc changes, before `V1` fix) | Exit 1 | 3/33 failed in `SqlBackfillAndConsistencyTest` — exposed inherited H2 2.2.224 `IDENTITY` incompatibility in `V1__initial.sql` |
| `./gradlew test --rerun-tasks` (latest — parser hardening + orphan `MSG_REF` check) | **Exit 0** | **39/39 passed, 0 failed, 0 skipped** (1s) |
| `./verify.sh` (final, executable directly) | **Exit 0** | 522 read, 256 written, 41 skipped; `9075` exact match; `4821` honest `-7500.00` discrepancy |
| `./gradlew run --args="migrate"` | **Exit 0** | Applied `V1`, `V2`, `V3`; `ledger rows: 15 (legacy=15, ingest=0)` |
| `./gradlew run --args="ingest fixtures/corpus-a.jsonl"` (1st run) | **Exit 0** | `Stats[messagesRead=522, transactionsWritten=256, messagesSkipped=41]`, `ledger rows: 271 (legacy=15, ingest=256)` |
| `./gradlew run --args="report submission/"` | **Exit 0** | `wrote 3 files to submission (256 transactions)` — committed in `submission/` |
| `./gradlew run --args="ingest fixtures/corpus-a.jsonl"` (2nd run) | **Exit 0** | `Stats[messagesRead=522, transactionsWritten=0, messagesSkipped=41]`, `ledger rows: 271` (idempotent) |
| `./gradlew run --args="backfill --dynamodb"` (live DynamoDB Local 3.3.2) | **Exit 0** | 1st run: `Result[read=271, written=266, skipped=5]`; 2nd run: `Result[read=271, written=0, skipped=271]` |
| `./gradlew run --args="check-consistency --dynamodb"` (live DynamoDB Local 3.3.2) | **Exit 0** | `divergences: 0` |
| `./gradlew run --args="benchmark 100000 --dynamodb"` (live DynamoDB Local 3.3.2) | **Exit 0** | Real wire-level `ScannedCount`/`Count`: Q1 `1,080/1,080`, Q2 `1/1`, Q3 `1/1` (200,004 total items, 16s) |

## 2. JUnit 5 Suite Breakdown

| Test Class | Tests | Failures | Errors | Skipped | Focus |
|---|---|---|---|---|---|
| `AmountsTest` | 10 | 0 | 0 | 0 | Original cases + `INC-2026-09-11` integer-rupee regressions, single decimal, 3-decimal rejection, null/blank |
| `DynamoDbDocumentStoreWireTest` | 1 | 0 | 0 | 0 | Real HTTP mock endpoint verifying SigV4, `DescribeTable`→`CreateTable`, atomic `TransactWriteItems`, idempotent skip, Q2/Q3 `GetItem`, multi-page `Query` pagination |
| `NormalizedTxnContractTest` | 6 | 0 | 0 | 0 | Frozen output contract (unmodified) |
| `ParsersTest` | 10 | 0 | 0 | 0 | HDFC V1/V2/Card/E-mandate, ICICI V1/V2, email UTC→IST midnight crossing, OTP/promo/phishing/delivery rejection, DLT suffix & operator-prefix trust, quoted-template & foreign-link phishing rejection, benign merchant-word preservation |
| `IngestAndReportsTest` | 7 | 0 | 0 | 0 | Full `corpus-a` totals & ₹7,500 discrepancy, re-ingest idempotency, overlapping-corpus merge + cross-batch transfer pairing, credit-card `Avl Limit` exclusion, transfer/decoy/micro boundary, missing debit & credit reconciliation, empty/malformed corpus |
| `DocumentStoreTest` | 2 | 0 | 0 | 0 | Q1 newest-first, Q2 delta-only totals, Q3 `byMessageId`, 10k-txn index efficiency |
| `SqlBackfillAndConsistencyTest` | 3 | 0 | 0 | 0 | SQL provenance & idempotency, `Backfill` dedup + crash recovery after partial failure, `ConsistencyChecker` detecting 9 tamper modes (merchant, totals, missing txn, phantom account, missing/tampered `msg_ref`, amount, direction, orphan `MSG_REF`) |
| **Total** | **39** | **0** | **0** | **0** | |

## 3. Not Executed on This Host

- `docker compose up -d` wrapper check: Docker CLI is not installed on this machine (`docker not found`), so DynamoDB Local (`3.3.2` JAR) was executed directly on port `8000` to verify live wire protocol, backfill, consistency checking, and the 100k benchmark.
