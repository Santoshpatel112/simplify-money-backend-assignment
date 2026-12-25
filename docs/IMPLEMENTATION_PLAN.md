# Implementation Plan — Simplify Money `ledger-sync`

Source of truth:
- Assignment document: *Software Engineer/Intern (Backend, Java) — Assignment (Simplify Money · Ledger Sync)*
- Repository specification: `README.md` and `incident/INC-2026-09-11.md`
- Checkpoint totals: `fixtures/corpus-a-totals.json`

> Frozen files (MUST NOT be modified):
> - `src/main/java/in/simplifymoney/ledgersync/model/NormalizedTxn.java`
> - `src/main/java/in/simplifymoney/ledgersync/model/Category.java`
> - `src/test/java/in/simplifymoney/ledgersync/NormalizedTxnContractTest.java`

---

## 1. Mandatory Requirements Matrix

| ID | Requirement | Existing Files | Work Needed | Inputs / Outputs | Dependencies | Status |
|---|---|---|---|---|---|---|
| R1 | Fix `INC-2026-09-11` amount parsing bug | `parse/Amounts.java`, `test/AmountsTest.java` | Allow optional decimal digits (`\.[0-9]{1,2}`), forbid trailing digits (`(?![0-9])`), strip balance clauses in `Amounts.first()` as defense-in-depth, and extract anchored amount groups in parsers. Add regression tests covering integer amounts with `Avl Bal`. | SMS/email bodies -> exact `BigDecimal` scale 2 | None | Completed |
| R2 | Complete `IciciSmsParser` | `parse/IciciSmsParser.java` | Support ICICI V2 format (`ICICI Bank Acct XX<last4> Dr|Cr <amt> on dd-MMM-yyyy HH:mm; <merchant> ref no <ref>. BalAvl <bal>`). | `RawMessage` -> `Optional<ParsedTxn>` | R1 | Completed |
| R3 | Implement `EmailParser` & register it | `parse/EmailParser.java`, `parse/Parsers.java`, `parse/Dates.java` | Parse bank alert emails (`Date:`, `Subject:`, `account ending`, `debited/credited with`, `Merchant / Remarks`, `Transaction reference`). Convert RFC-2822 offsets (including `+0000` UTC) to IST (`+05:30`). Register in `Parsers`. | `RawMessage` -> `Optional<ParsedTxn>` | R1 | Completed |
| R4 | Harden `HdfcSmsParser` & non-txn filtering | `parse/HdfcSmsParser.java`, `parse/ParsedTxn.java` | Extract anchored amounts; handle `E-mandate!` confirmation alerts when `statedBalance != null`; track `BalanceKind` (`ACCOUNT_BALANCE` vs `CREDIT_LIMIT` vs `NONE`); ensure OTPs, balance enquiries, loan promos, delivery alerts, and phishing SMS are strictly rejected. | `RawMessage` -> `Optional<ParsedTxn>` | R1 | Completed |
| R5 | Deduplication & idempotent ingestion | `ingest/IngestService.java`, `store/SqlLedgerStore.java` | Deduplicate across re-uploads and SMS+email pairs by natural key `(accountLast4, occurredAt IST epochSec, direction, amount)`. Merge and sort `sourceMessageIds`. Handle re-runs idempotently without duplicate rows. Preserve `V2__seed.sql` legacy rows untouched. | `corpus-a.jsonl` -> deduplicated `NormalizedTxn` list | R2, R3, R4 | Completed |
| R6 | Categorization (`SPEND`, `INCOME`, `MICRO`, `TRANSFER`) | `ingest/TransactionCategorizer.java` (new), `ingest/IngestService.java` | Detect internal transfers by matching opposite-direction legs of equal amount on different accounts within 15 minutes (1:1 nearest match; avoids misclassifying `IMPS/P2A/RAHUL SHARMA` or unmatched `NEFT INWARD SELF`). Classify remaining debits <= `100.00` with `\bUPI\b` (case-insensitive, catches `UPI MANDATE VERIFY`) as `MICRO`, other debits as `SPEND`, credits as `INCOME`. | Deduplicated `ParsedTxn` -> `NormalizedTxn` with category | R5 | Completed |
| R7 | Reports (`ledger.json`, `summary.json`, `reconciliation.json`) | `report/Reports.java`, `App.java`, `SelfCheck.java` | Fix `Reports.summary()` so `spend` excludes `MICRO` and `TRANSFER`, `income` excludes `TRANSFER`, and `micro_count`, `micro_total`, `transferred_out`, `transferred_in` are computed accurately with `BigDecimal`. Implement `Reports.reconciliation()` using chronological bank `ACCOUNT_BALANCE` chain (skipping `CREDIT_LIMIT` card accounts) to detect missing transactions honestly without fabricating rows. | Ledger + optional balance metadata -> 3 JSON documents | R6 | Completed |
| R8 | SQL schema & persistence upgrades | `db/migration/V3__provenance_and_balances.sql` (new), `store/SqlLedgerStore.java` | Add nullable `balance_after`, `balance_kind`, `txn_key`, and `origin` (`'legacy'` default for `V2__seed.sql`, `'ingest'` for ingested rows). Keep `V1__initial.sql` and `V2__seed.sql` unmodified. Implement idempotent upsert on `txn_key`. | SQL H2 DB (`data/ledger`) | R5 | Completed |
| R9 | Document Store (DynamoDB single-table) + `docker-compose.yml` | `store/DocumentStore.java`, `store/SingleTableDocumentModel.java` (new), `store/DynamoDbDocumentStore.java` (new), `store/InMemoryDocumentStore.java` (new), `docker-compose.yml` (new) | Single-table DynamoDB design serving Q1 (month newest-first, `ConsistentRead`, `LastEvaluatedKey` pagination), Q2 (account category totals), Q3 (`byMessageId`) directly via `PK`/`SK`. Atomic `TransactWriteItems` writes (<=100 items), idempotent write-skip, HTTP 400 healthcheck & `user: root` in `docker-compose.yml`. Zero extra jars for `./verify.sh`. | `NormalizedTxn` <-> DynamoDB items & query metrics | R6 | Completed |
| R10 | `Backfill` (crash-safe, idempotent, deduplicating) | `store/Backfill.java` | Read all SQL rows (including dirty legacy duplicates), canonicalize by natural key, merge `sourceMessageIds`, skip already-synced items in target store, and update category totals by delta only. | `SqlLedgerStore` -> `DocumentStore`, returns `Result(read, written, skipped)` | R8, R9 | Completed |
| R11 | `ConsistencyChecker` (deep field-level diff) | `store/ConsistencyChecker.java` | Compare canonicalized SQL vs `DocumentStore` on missing txns, extra/phantom txns, amount/direction/category/merchant/`occurredAt`/`sourceMessageIds` mismatches, per-account `categoryTotals`, and `byMessageId` lookup integrity. | `SqlLedgerStore` + `DocumentStore` -> `List<Divergence>` | R8, R9, R10 | Completed |
| R12 | Automated test suite (JUnit 5) | `src/test/java/in/simplifymoney/ledgersync/*Test.java` | Add comprehensive unit & integration tests covering incident regression, parsers, non-txn rejection, UTC->IST conversion, dedup & idempotency, transfer/micro rules, balance reconciliation, SQL upsert, backfill idempotency/partial-failure recovery, consistency checker tampering detection, and document store query counts. | `./gradlew test` & `./verify.sh` | R1–R11 | Completed |
| R13 | Deliverables & documentation | `README.md`, `docs/APPROACH.md`, `docs/INCIDENT_NOTE.md`, `docs/TESTING.md`, `docs/FINAL_SUBMISSION_CHECKLIST.md`, `submission/*.json` | Generate `submission/{ledger,summary,reconciliation}.json` reproducibly via `App`. Document 5-line incident note, decision log, corpus discoveries, document model & 6 numbers, AI disclosure, unfinished items, walkthrough video prep notes. | Markdown docs + JSON outputs | R1–R12 | Completed |

---

## 2. Manual / External Deliverables (Not Automatable in Code)

| ID | Deliverable | Status | Owner Action |
|---|---|---|---|
| M1 | Task 0 — App download, profile, 3 friend referrals, feedback one-pager, social follows | Needs manual action | Complete in Simplify Money app and compile one-pager with screenshots |
| M2 | Task 1 — Track flow teardown (1–2 pages with screenshots) | Needs manual action | Connect data source in Track, inspect real transactions, document teardown |
| M3 | Live `docker compose up` verification of `amazon/dynamodb-local` | Needs manual action | Docker is not installed on this host; run on a Docker-enabled machine |
| M4 | Walkthrough video (max 5 min, unlisted YouTube/Loom) | Needs manual action | Record demo following checklist in `docs/APPROACH.md` |
| M5 | Updated CV & submission email to `talent.acquisition@simplifymoney.in` | Needs manual action | Attach deliverables and send email |

---

## 3. Edge Cases Identified from `fixtures/corpus-a.jsonl`

1. **Integer rupee amounts** (38 SMS messages / 24 unique SMS txns + 2 emails): `Rs.5`, `INR 18,000`, `INR20`, `Rs 8,000`, etc.
2. **UTC-offset email timestamps**: `m-00131-cd229b` is `Sat, 18 Jul 2026 18:50:00 +0000`, which becomes `2026-07-19T00:20:00+05:30` (crosses midnight!).
3. **E-mandate alert (`m-00153-5f75ad` / `m-00376-2d5be1`)**: phrased `"will be deducted"` yet quotes post-debit `Avl Bal: Rs.46,868.04` and pairs with confirmed email `m-00154-a052c7`. Parse only when `statedBalance != null`.
4. **Credit card `Avl Limit` (`x3310`)**: NOT a running savings balance; exclude from running balance reconciliation.
5. **Missing ₹7,500.00 debit on `**4821`**: No message exists in `corpus-a.jsonl` between `2026-07-29T11:53:00+05:30` (`bal 36054.05`) and `2026-07-29T17:06:00+05:30` (`DEBIT 75.00`, `bal 28479.05`). Do NOT fabricate; report in `reconciliation.json`.
6. **Decoy transfer (`IMPS/P2A/RAHUL SHARMA`, ₹12,000 debit on `4821` at `18:40`)**: Same day and amount as the true `PARAG KAPOOR` transfer at `13:14`/`13:16`, but no credit leg exists. Must stay `SPEND`.
7. **External self credit (`NEFT INWARD SELF`, ₹18,000 credit on `9075`)**: No debit leg on user's accounts in corpus; stays `INCOME`.
8. **UPI without slash (`UPI MANDATE VERIFY`, ₹0.50 debit on `9075`)**: Must classify as `MICRO` using `\bUPI\b`, not `"UPI/"`.
9. **Close genuine transactions**: Two `BLINKIT` debits of `249.00` on `4821` at `13:41` and `13:44` (3 min apart) both reduce `Avl Bal` — must NOT be merged.
10. **Hostile / non-transaction messages**: Phishing (`VK-ICICIB`), OTPs, balance enquiries, loan promos, courier/Swiggy tracking updates.

---

## 4. Testing Strategy

- Keep `NormalizedTxnContractTest` untouched and green.
- Actual JUnit 5 test suite (**36/36 passed**): `AmountsTest` (10), `NormalizedTxnContractTest` (6), `ParsersTest` (7), `IngestAndReportsTest` (7), `DocumentStoreTest` (2), `DynamoDbDocumentStoreWireTest` (1), `SqlBackfillAndConsistencyTest` (3).
- Verify end-to-end against `fixtures/corpus-a.jsonl` and `fixtures/corpus-a-totals.json` via both `./gradlew test` and executable `./verify.sh`.
- Run 100,000-transaction benchmark against the single-table document model and report exact examined vs returned counts.
- Optional improvements (deferred): HTTP REST API wrapper, AWS SDK v2 transport option, Flyway integration.
