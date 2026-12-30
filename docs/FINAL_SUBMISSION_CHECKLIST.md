# Final Submission Checklist

Status legend: **Completed** | **Needs manual action** | **Blocked**

| # | Deliverable / Requirement | Status | Location / Notes |
|---|---|---|---|
| 1 | Frozen files untouched (`NormalizedTxn`, `Category`, `NormalizedTxnContractTest`) | Completed | Verified via `git diff 5c06fec -- ...` |
| 2 | `INC-2026-09-11` reproduced, root cause identified, blast radius quantified, fixed, regression test added | Completed | `Amounts.java`, `AmountsTest.java`, `ParsersTest.java`, `docs/INCIDENT_NOTE.md` |
| 3 | Five-line production incident note | Completed | `docs/INCIDENT_NOTE.md` |
| 4 | All bank parsers implemented (`HdfcSmsParser`, `IciciSmsParser` V1+V2, `EmailParser` with UTC→IST, settled e-mandate, `SenderTrust` DLT/domain/link validation, noise/phishing rejected) | Completed | `src/main/java/.../parse/` |
| 5 | Deduplication & idempotent re-ingestion | Completed | `IngestService.java`, `TxnKey.java`, verified with double-run (`transactionsWritten=0`) |
| 6 | Categorization (`SPEND`, `INCOME`, `MICRO`, `TRANSFER`) with no hardcoded names | Completed | `TransactionCategorizer.java` |
| 7 | `ledger.json`, `summary.json`, `reconciliation.json` generated from real code and committed | Completed | `submission/{ledger,summary,reconciliation}.json` (tracked in git, validated schema & totals) |
| 8 | Document store single-table design (`DynamoDbDocumentStore` + `InMemoryDocumentStore` + `docker-compose.yml`) | Completed | Single-table `PK`/`SK`, atomic `TransactWriteItems`, `ConsistentRead`, `LastEvaluatedKey` pagination, HTTP 400 healthcheck & `user: root`; verified live against DynamoDB Local 3.3.2 |
| 9 | Examined vs returned counts at 100,000 transactions | Completed | Measured live against DynamoDB Local 3.3.2 (`1080/1080`, `1/1`, `1/1` across 200,004 items) |
| 10 | `Backfill` (deduplicating, idempotent, crash-safe) | Completed | `Backfill.java` + `SqlBackfillAndConsistencyTest` + live DynamoDB Local run (`266` written, `0` on retry) |
| 11 | `ConsistencyChecker` (field-level + totals + `byMessageId` + phantom + orphan `MSG_REF` detection) | Completed | `ConsistencyChecker.java` + 9 tamper modes tested + live DynamoDB Local run (`divergences: 0`) |
| 12 | `README.md`, decision log, AI disclosure, unfinished list | Completed | `README.md`, `docs/APPROACH.md`, `docs/TESTING.md`, `docs/IMPLEMENTATION_PLAN.md` |
| 13 | Real commit history (not one squashed commit) | Completed | Clean milestone commits in git history |
| 14 | Executable `./verify.sh` & JUnit 5 test suite | Completed | `./verify.sh` (`+x`, pure JDK 17) passes; `./gradlew test` **39/39 passed** |
| 15 | Live DynamoDB Local verification (`backfill`, `check-consistency`, `benchmark 100000`) | Completed | Verified live against DynamoDB Local 3.3.2 on port `8000` (note: `docker compose up -d` wrapper not run locally due to no Docker CLI) |
| 16 | Task 0 — App download, profile, 3 referrals, feedback one-pager with screenshots, social follows | Needs manual action | Template ready at `docs/TASK0_COMMON_ASSIGNMENT.md` — add real phone screenshots & 3 friends' feedback |
| 17 | Task 1 — Track & Kuber.AI teardown (1–2 pages with screenshots) | Needs manual action | Template ready at `docs/TASK1_TRACK_TEARDOWN.md` — add real phone screenshots & observed wrong/missed txns |
| 18 | Walkthrough recording (max 5 min, unlisted YouTube or Loom) | Needs manual action | Record using checklist in `docs/APPROACH.md` |
| 19 | Push repo (public fork/link or zip), updated CV, and send submission email | Needs manual action | Email `talent.acquisition@simplifymoney.in` with subject `Simplify Money | Software Engineer/Intern - BE | <Your Name>` |
