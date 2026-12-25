package in.simplifymoney.ledgersync.report;

import in.simplifymoney.ledgersync.ingest.LedgerRecord;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.parse.ParsedTxn.BalanceKind;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Generates the three required output documents:
 *  - ledger.json         (one entry per real, deduplicated transaction)
 *  - summary.json        (per-account spend/income excluding MICRO and TRANSFER)
 *  - reconciliation.json (balance-chain gaps that the ledger cannot account for)
 */
public final class Reports {

    private Reports() {}

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

    public static Map<String, Object> summary(List<NormalizedTxn> ledger) {
        Map<String, Object> accounts = new LinkedHashMap<>();
        for (String acct : new TreeSet<>(ledger.stream()
                .map(NormalizedTxn::accountLast4).toList())) {

            BigDecimal spend = ZERO;
            BigDecimal income = ZERO;
            int microCount = 0;
            BigDecimal microTotal = ZERO;
            BigDecimal transferredOut = ZERO;
            BigDecimal transferredIn = ZERO;

            for (NormalizedTxn t : ledger) {
                if (!t.accountLast4().equals(acct)) continue;
                switch (t.category()) {
                    case SPEND -> spend = spend.add(t.amount());
                    case INCOME -> income = income.add(t.amount());
                    case MICRO -> {
                        microCount++;
                        microTotal = microTotal.add(t.amount());
                    }
                    case TRANSFER -> {
                        if (t.direction() == Direction.DEBIT) {
                            transferredOut = transferredOut.add(t.amount());
                        } else {
                            transferredIn = transferredIn.add(t.amount());
                        }
                    }
                }
            }

            Map<String, Object> a = new LinkedHashMap<>();
            a.put("spend", spend.toPlainString());
            a.put("income", income.toPlainString());
            a.put("micro_count", microCount);
            a.put("micro_total", microTotal.toPlainString());
            a.put("transferred_out", transferredOut.toPlainString());
            a.put("transferred_in", transferredIn.toPlainString());
            accounts.put(acct, a);
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("accounts", accounts);
        return doc;
    }

    public static Map<String, Object> ledgerDocument(List<NormalizedTxn> ledger) {
        List<NormalizedTxn> sorted = new ArrayList<>(ledger);
        sorted.sort(Comparator
                .comparing((NormalizedTxn t) -> t.occurredAt().withOffsetSameInstant(Dates.IST))
                .thenComparing(NormalizedTxn::accountLast4)
                .thenComparing(NormalizedTxn::direction)
                .thenComparing(NormalizedTxn::amount)
                .thenComparing(t -> t.sourceMessageIds().get(0)));

        List<Object> rows = sorted.stream().map(t -> {
            List<String> sortedIds = t.sourceMessageIds().stream().distinct().sorted().toList();
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("account_last4", t.accountLast4());
            r.put("occurred_at", Dates.formatIso(t.occurredAt()));
            r.put("direction", t.direction().name().toLowerCase());
            r.put("amount", t.amount().toPlainString());
            r.put("category", t.category().name());
            r.put("merchant", t.merchant());
            r.put("source_message_ids", sortedIds);
            return (Object) r;
        }).toList();
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("transactions", rows);
        return doc;
    }

    /**
     * Legacy overload when bank-stated balances are unavailable. Returns an
     * empty discrepancies list rather than fabricating findings.
     */
    public static Map<String, Object> reconciliation(List<NormalizedTxn> ledger) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("discrepancies", List.of());
        return doc;
    }

    /**
     * Walks each savings account's chronological balance chain using the bank's
     * stated available balance (excluding credit card limit quotes). Any jump
     * between expected balance and stated balance is emitted verbatim.
     */
    public static Map<String, Object> reconciliationFromRecords(List<LedgerRecord> records) {
        Map<String, List<LedgerRecord>> byAccount = new TreeMap<>();
        for (LedgerRecord r : records) {
            byAccount.computeIfAbsent(r.txn().accountLast4(), k -> new ArrayList<>()).add(r);
        }

        List<Object> discrepancies = new ArrayList<>();

        for (Map.Entry<String, List<LedgerRecord>> entry : byAccount.entrySet()) {
            String acct = entry.getKey();
            List<LedgerRecord> acctRecords = entry.getValue();
            acctRecords.sort(Comparator
                    .comparing((LedgerRecord r) -> r.txn().occurredAt().withOffsetSameInstant(Dates.IST))
                    .thenComparing(r -> r.txn().direction())
                    .thenComparing(r -> r.txn().amount())
                    .thenComparing(r -> r.txn().sourceMessageIds().get(0)));

            BigDecimal expectedBalance = null;
            OffsetDateTime prevTime = null;
            BigDecimal prevBalance = null;

            for (LedgerRecord r : acctRecords) {
                NormalizedTxn t = r.txn();
                OffsetDateTime currentTime = t.occurredAt().withOffsetSameInstant(Dates.IST);
                boolean hasAccountBalance = r.balanceKind() == BalanceKind.ACCOUNT_BALANCE
                        && r.statedBalance() != null;

                if (expectedBalance == null) {
                    if (hasAccountBalance) {
                        expectedBalance = r.statedBalance();
                        prevTime = currentTime;
                        prevBalance = r.statedBalance();
                    }
                    continue;
                }

                expectedBalance = switch (t.direction()) {
                    case DEBIT -> expectedBalance.subtract(t.amount());
                    case CREDIT -> expectedBalance.add(t.amount());
                };

                if (hasAccountBalance) {
                    BigDecimal diff = r.statedBalance().subtract(expectedBalance);
                    if (diff.signum() != 0) {
                        String kind = diff.signum() < 0 ? "drop (likely missing debit alert)"
                                : "increase (likely missing credit alert)";
                        String note = String.format(
                                "Unaccounted balance %s of %s between %s (bal %s) and %s "
                                        + "(derived %s vs bank stated %s, before/at %s %s)",
                                kind,
                                diff.toPlainString(),
                                Dates.formatIso(prevTime),
                                prevBalance.toPlainString(),
                                Dates.formatIso(currentTime),
                                expectedBalance.toPlainString(),
                                r.statedBalance().toPlainString(),
                                t.direction().name().toLowerCase(),
                                t.amount().toPlainString());

                        Map<String, Object> d = new LinkedHashMap<>();
                        d.put("account_last4", acct);
                        d.put("occurred_at", Dates.formatIso(currentTime));
                        d.put("amount", diff.abs().setScale(2).toPlainString());
                        d.put("note", note);
                        discrepancies.add(d);
                    }
                    // Anchor to the bank's stated balance so one missing txn does not cascade.
                    expectedBalance = r.statedBalance();
                    prevTime = currentTime;
                    prevBalance = r.statedBalance();
                }
            }
        }

        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("discrepancies", discrepancies);
        return doc;
    }

    public static Map<Category, BigDecimal> byCategory(List<NormalizedTxn> ledger) {
        Map<Category, BigDecimal> out = new LinkedHashMap<>();
        for (Category c : Category.values()) out.put(c, ZERO);
        for (NormalizedTxn t : ledger) {
            out.put(t.category(), out.get(t.category()).add(t.amount()));
        }
        return out;
    }
}
