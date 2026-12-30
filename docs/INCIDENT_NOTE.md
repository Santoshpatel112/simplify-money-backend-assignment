# Incident Note — `INC-2026-09-11`

## Five-Line Channel Note (for `#incidents`)

1. **What broke:** Whole-rupee transactions (e.g., `Rs.5` water can) recorded the bank's stated available balance (`Rs.92,213.10`) as the transaction amount, causing `ledger.balance.divergence` (`-1,254,130.19` on `**4821`).
2. **Root cause:** `src/main/java/in/simplifymoney/ledgersync/parse/Amounts.java:18` required two decimal digits (`\.[0-9]{2}`), so integer amounts failed to match and `Matcher.find()` silently fell through to `Avl Bal`.
3. **Who was affected (blast radius):** Any message whose transaction amount lacked `.XX` before a decimal balance; in `corpus-a.jsonl`, **40 raw messages covering 25 unique transactions** — **38 SMS** across **24 unique transactions** (`13` on `**4821`, `11` on `**9075`, `0` on `x3310`) silently captured `Avl Bal`, plus **2 emails** (`m-00002-69e4cd` on `**4821`, `m-00043-4add25` on `**9075`) that would have returned `null` (1 additional touched transaction on `**4821`).
4. **How it was found & fixed:** Reproduced with `./verify.sh` (`**4821` derived `-1,213,003.85` vs bank `41,126.34`, diff `-1,254,130.19`); made decimals optional (`(?:\.[0-9]{1,2})?(?![0-9]|\.[0-9])`), stripped trailing balance clauses in `Amounts.first()`, and switched parsers to anchored capture groups.
5. **Why it cannot recur:** Added regression tests in `AmountsTest` and `ParsersTest` (all existing tests stayed green only because they used `.50`, `.33`, `.00`), plus chronological balance-chain reconciliation in `Reports.reconciliationFromRecords` to alert on unexplained jumps immediately.

---

## Detailed Root-Cause Analysis

### Reproduction (Before Fix)
Running baseline `./verify.sh` on the unmodified starter code reproduced the exact production alert from `incident/INC-2026-09-11.md` and `incident/app.log`:

```text
**4821  txns 232 (expected 146)
         balance from ledger -1213003.85, bank says 41126.34, difference -1254130.19
```

In `incident/app.log`, message `m-00004-9c11ae` (corresponding to `m-00022-2f118b` in `fixtures/corpus-a.jsonl`) logged:
```text
body_head="Rs.5 debited from a/c **4821 on 04-07-26 at 07:19 to UPI/WATER CAN. Avl Bal: Rs.92,213.10."
amount_extracted=92213.10
```
And `m-00138-77c0d1` (`INR 18,000` credit with `Avl Bal Rs.49,882.25`) logged `amount_extracted=49882.25`.

### Why the Existing Test Suite Stayed Green
Every test in the original `AmountsTest.java` tested amounts containing `.50`, `.33`, or `.00` (`Rs.2,499.50`, `INR 333.33`, `Rs.45,000.00`). None tested a whole-rupee transaction amount followed by a decimal `Avl Bal` clause.

### Exact Rule Defining Affected Messages
A message is affected when:
1. Its transaction amount is written without `.XX` decimal digits (e.g., `Rs.5`, `INR 18,000`, `INR20`, `Rs 8,000`), **and**
2. Either a later decimal rupee figure (typically `Avl Bal` / `Available Balance` / `BalAvl`) exists in the same body (causing silent balance capture), or no later figure exists (causing `null` / dropped transaction).

### Blast Radius in `fixtures/corpus-a.jsonl`
| Channel | Affected raw messages | Affected unique transactions | Accounts |
|---|---|---|---|
| SMS (`AD-HDFCBK-S`, `VM-ICICIB-T`) | 38 | 24 | `4821`: 13, `9075`: 11, `3310`: 0 |
| Email (`alerts@hdfcbank.net`, `alerts@icicibank.com`) | 2 (`m-00002-69e4cd`, `m-00043-4add25`) | 1 additional (`45000.00` on `4821` had decimal SMS; `2750.00` on `9075` already counted above) | `4821`: 1 msg, `9075`: 1 msg |
| **Total** | **40** | **25** (`24` corrupted via SMS + `1` email-only `null`) | `4821`: 14, `9075`: 11 |

### Legacy Row in `db/migration/V2__seed.sql`
`V2__seed.sql` still contains `m-legacy-0041` (`4821`, `DEBIT`, `92213.10`, `UPI/WATER CAN`) as historical production state. It was **left untouched** so `Backfill` and `ConsistencyChecker` continue operating against the documented legacy dataset; it must be corrected via an explicit operational remediation script/runbook if this service were live.

### Defense-in-Depth Fix Applied
1. `Amounts.AMOUNT` now matches optional 1–2 decimal places with negative lookahead `(?![0-9]|\.[0-9])` so truncated prefixes of >2-decimal numbers are rejected.
2. `Amounts.first()` strips any trailing balance/limit clause (`Avl Bal`, `Available Balance`, `BalAvl`, `Avl Limit`) before scanning.
3. `HdfcSmsParser`, `IciciSmsParser`, and `EmailParser` extract amounts directly from their anchored transaction regex group instead of calling `Amounts.first(body)` across the whole message.
4. Regression tests added in `AmountsTest` and `ParsersTest`.
