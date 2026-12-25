# Final Submission Checklist

Status legend: **Completed** | **Needs manual action** | **Blocked**

| # | Deliverable / Requirement | Status | Location / Notes |
|---|---|---|---|
| 1 | Frozen files untouched (`NormalizedTxn`, `Category`, `NormalizedTxnContractTest`) | Completed | Verified via `git diff 5c06fec -- ...` |
| 2 | `INC-2026-09-11` reproduced, root cause identified, blast radius quantified, fixed, regression test added | Completed | `Amounts.java`, `AmountsTest.java`, `ParsersTest.java`, `docs/INCIDENT_NOTE.md` |
| 3 | Five-line production incident note | Completed | `docs/INCIDENT_NOTE.md` |
| 4 | All bank parsers implemented (`HdfcSmsParser`, `IciciSmsParser` V1+V2, `EmailParser` with UTC→IST, settled e-mandate, noise/phishing rejected) | Completed | `src/main/java/.../parse/` |
| 5 | Deduplication & idempotent re-ingestion | Completed | `IngestService.java`, `TxnKey.java`, verified with double-run (`transactionsWritten=0`) |
| 6 | Categorization (`SPEND`, `INCOME`, `MICRO`, `TRANSFER`) with no hardcoded names | Completed | `TransactionCategorizer.java` |
| 7 | `ledger.json`, `summary.json`, `reconciliation.json` generated from real code | Completed | `submission/{ledger,summary,reconciliation}.json` (validated schema & totals) |
| 8 | Document store single-table design (`DynamoDbDocumentStore` + `InMemoryDocumentStore` + `docker-compose.yml`) | Completed | Single-table `PK`/`SK`, atomic `TransactWriteItems`, `ConsistentRead`, `LastEvaluatedKey` pagination, HTTP 400 healthcheck & `user: root`; wire protocol verified via `DynamoDbDocumentStoreWireTest` |
| 9 | Examined vs returned counts at 100,000 transactions | Completed | Measured via `InMemoryDocumentStore` simulation (`1080/1080`, `1/1`, `1/1`); live DynamoDB Local run pending Docker host |
| 10 | `Backfill` (deduplicating, idempotent, crash-safe) | Completed | `Backfill.java` + `SqlBackfillAndConsistencyTest` |
| 11 | `ConsistencyChecker` (field-level + totals + `byMessageId` + phantom detection) | Completed | `ConsistencyChecker.java` + 8 tamper modes tested (merchant, totals, missing txn, phantom account, missing/tampered `msg_ref`, amount, direction) |
| 12 | `README.md`, decision log, AI disclosure, unfinished list | Completed | `README.md`, `docs/APPROACH.md`, `docs/TESTING.md`, `docs/IMPLEMENTATION_PLAN.md` |
| 13 | Real commit history (not one squashed commit) | Completed | Local git repo with 6 clean milestone commits (`5c06fec` → `4bce2b1`, not pushed) |
| 14 | Executable `./verify.sh` & JUnit 5 test suite | Completed | `./verify.sh` (`+x`, pure JDK 17) passes; `./gradlew test` **36/36 passed** |
| 15 | Verify `docker compose up -d` + live `amazon/dynamodb-local` backfill/consistency/benchmark | Blocked | Docker is not installed on this machine. Next step: run `docker compose up -d`, then `./gradlew run --args="backfill --dynamodb"` and `./gradlew run --args="check-consistency --dynamodb"` on a Docker-enabled machine. |
| 16 | Task 0 — App download, profile, 3 referrals, feedback one-pager with screenshots, social follows | Needs manual action | Complete in Simplify Money mobile app and attach PDF/one-pager |
| 17 | Task 1 — Track flow teardown (1–2 pages with screenshots) | Needs manual action | Use Track screen in Simplify Money app and document 2 missed/wrong txns, trust analysis, 3 changes |
| 18 | Walkthrough recording (max 5 min, unlisted YouTube or Loom) | Needs manual action | Record using checklist in `docs/APPROACH.md` |
| 19 | Push repo (public fork/link or zip), updated CV, and send submission email | Needs manual action | Email `talent.acquisition@simplifymoney.in` with subject `Simplify Money | Software Engineer/Intern - BE | <Your Name>` |
