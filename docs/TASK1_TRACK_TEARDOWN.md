# Task 1 — Simplify Money Track & Kuber.AI Teardown (1–2 Pages)

> **Action required before emailing:** Complete this teardown using your real Simplify Money app session. Replace every `[INSERT SCREENSHOT: ...]` and `[FILL: ...]` block with your actual screenshots, two real transactions that Track got wrong or missed, and your honest trust assessment.

---

## 1. End-to-End Walkthrough (Screenshots of Each Stage)

### Stage A — Permission Request & Data Source Connection
> `[INSERT SCREENSHOT: SMS / Gmail / Account Aggregator permission prompt in Simplify Money]`

- **What happened:** `[FILL: Describe how the app asked for SMS/email access, what copy it showed, and how safe/clear the data-scope explanation felt.]`

### Stage B — Syncing & Parsing Progress
> `[INSERT SCREENSHOT: Syncing screen / progress indicator while reading messages]`

- **What happened:** `[FILL: How long did sync take? Did it show how many messages/accounts were detected, or was it an opaque spinner?]`

### Stage C — Resulting Track Transaction List & Kuber.AI Summary
> `[INSERT SCREENSHOT: Track ledger list + Kuber.AI response/insight screen]`

- **What happened:** `[FILL: How were accounts, spend totals, UPI micro-spends, and Kuber.AI answers presented?]`

---

## 2. Two Real Transactions Track Got Wrong or Missed

### Issue 1 — `[FILL: e.g., Self-transfer counted as Spend / Duplicate SMS+Email / Wrong Amount / Missed Debit]`
- **Bank SMS / Email (ground truth):**
  > `[INSERT SCREENSHOT: Actual bank SMS or email with sensitive digits masked]`
  - Date/Time: `[FILL]` · Account: `[FILL: **XXXX]` · Actual Amount: `[FILL: ₹...]` · True Category: `[FILL]`
- **What Track / Kuber.AI showed:**
  > `[INSERT SCREENSHOT: Track row or missing gap in the list]`
  - `[FILL: Explain exactly what was wrong or missing.]`
- **Likely backend root cause:** `[FILL: e.g., SMS + email not deduplicated on canonical key, bank template variant not matched, own-account transfer pair not linked, or regex capturing wrong rupee figure.]`

### Issue 2 — `[FILL: e.g., Missed UPI debit / Credit card Avl Limit confusion / Miscategorized refund or mandate]`
- **Bank SMS / Email (ground truth):**
  > `[INSERT SCREENSHOT: Actual bank SMS or email with sensitive digits masked]`
  - Date/Time: `[FILL]` · Account: `[FILL: **XXXX]` · Actual Amount: `[FILL: ₹...]` · True Category: `[FILL]`
- **What Track / Kuber.AI showed:**
  > `[INSERT SCREENSHOT: Track row or missing gap in the list]`
  - `[FILL: Explain exactly what was wrong or missing.]`
- **Likely backend root cause:** `[FILL: Connect directly to what you saw in the SMS/email format.]`

---

## 3. Where I Trusted It vs. Where I Did Not

### Where I Trusted It
- `[FILL: e.g., Standard HDFC/ICICI UPI debits with clear merchant strings appeared quickly and matched bank SMS amounts.]`
- `[FILL: e.g., Monthly totals for straightforward card/merchant spends were directionally accurate.]`

### Where I Did Not Trust It
- **No provenance ("Why does this number say ₹X?"):** `[FILL: Note whether tapping a transaction shows the underlying SMS/email evidence or source message IDs; when a number looks off, users cannot verify it without leaving the app.]`
- **Silent gaps vs. honest reconciliation:** `[FILL: Note whether Track alerts the user when the bank's stated available balance jumps without a matching SMS, or silently displays an understated total.]`
- **Kuber.AI grounding:** `[FILL: Note whether Kuber.AI's answers/insights cited exact ledger numbers or hallucinated/averaged when asked a specific spend question.]`

---

## 4. Three Things I Would Change (and Why)

1. **Surface balance-chain reconciliation warnings directly in Track (Honest Numbers over Silent Gaps)**
   - **What:** Compare each savings alert's quoted `Avl Bal` against the running ledger balance. Whenever a gap appears (e.g., an SMS was dropped by the carrier or an unparsed bank template was skipped), show a non-intrusive *"₹X unaccounted between `<date1>` and `<date2>` — missing bank alert?"* banner.
   - **Why:** Users immediately notice when their monthly spend doesn't match their bank balance. Telling them *where* a message was missing builds far more trust than silently displaying a wrong total (this directly informed `reconciliation.json` in Task 2).

2. **One-tap Source Evidence & Recategorization on Every Transaction (and in Kuber.AI Citations)**
   - **What:** Let users tap any Track row (or any figure cited by Kuber.AI) to inspect the exact masked SMS/email snippet(s) that produced it, and collapse own-account transfers + ≤₹100 UPI micro-spends cleanly without losing traceability.
   - **Why:** Financial trust collapses the moment one row looks bogus (as in `INC-2026-09-11`). Showing the exact source evidence turns a "your app is broken" moment into a verifiable, fixable feedback loop.

3. **Strict Sender & Template Validation + Progressive Permission Onboarding**
   - **What:** Explain *before* the OS permission dialog that only transactional bank headers (`-S`/`-T` DLT suffixes, verified bank email domains) are parsed and OTPs/promos/phishing are discarded on-device; pair that with instant per-account sync progress.
   - **Why:** Friends' #1 objection to SMS/email sync is privacy anxiety, and #2 is junk/phishing/OTP noise leaking into the ledger. Making the trust boundary visible in UX and enforcing it in the parser (`SenderTrust`) solves both.
