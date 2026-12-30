package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.ingest.TxnKey;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Deeply verifies that the document store agrees with canonicalized SQL rows.
 *
 * Detects:
 *  1. Missing transactions in the document store
 *  2. Extra / phantom transactions in the document store
 *  3. Field-level tampering (category, merchant, source_message_ids, amount, direction, occurred_at)
 *  4. Divergent pre-aggregated categoryTotals per account
 *  5. Missing or tampered byMessageId lookup entries
 */
public final class ConsistencyChecker {

    private final SqlLedgerStore sql;
    private final DocumentStore documents;

    public ConsistencyChecker(SqlLedgerStore sql, DocumentStore documents) {
        this.sql = sql;
        this.documents = documents;
    }

    public List<Divergence> check() {
        List<Divergence> divergences = new ArrayList<>();
        Map<String, NormalizedTxn> sqlCanonical = Backfill.canonicalize(sql.all());

        // Gather all (account, month) partitions present in SQL.
        Set<String> accounts = new TreeSet<>();
        Set<AccountMonth> sqlPartitions = new TreeSet<>();
        Map<String, Map<Category, BigDecimal>> sqlTotals = new LinkedHashMap<>();

        for (NormalizedTxn t : sqlCanonical.values()) {
            accounts.add(t.accountLast4());
            YearMonth ym = YearMonth.from(t.occurredAt().withOffsetSameInstant(Dates.IST));
            sqlPartitions.add(new AccountMonth(t.accountLast4(), ym));
            sqlTotals.computeIfAbsent(t.accountLast4(), k -> SingleTableDocumentModel.emptyTotals())
                    .merge(t.category(), t.amount(), BigDecimal::add);
        }

        // Load document store transactions across known partitions (and all partitions if inspectable).
        Map<String, NormalizedTxn> docByKey = new LinkedHashMap<>();
        if (documents instanceof InspectableDocumentStore inspectable) {
            accounts.addAll(inspectable.knownAccounts());
            for (NormalizedTxn t : inspectable.allTransactions()) {
                sqlPartitions.add(new AccountMonth(
                        t.accountLast4(),
                        YearMonth.from(t.occurredAt().withOffsetSameInstant(Dates.IST))));
            }
        }

        for (AccountMonth am : sqlPartitions) {
            for (NormalizedTxn t : documents.forAccountMonth(am.accountLast4(), am.month())) {
                docByKey.put(TxnKey.of(t), t);
            }
        }

        // 1. Check every SQL canonical transaction exists in docs and matches field-by-field.
        for (Map.Entry<String, NormalizedTxn> entry : sqlCanonical.entrySet()) {
            String key = entry.getKey();
            NormalizedTxn expected = entry.getValue();
            NormalizedTxn actual = docByKey.get(key);

            if (actual == null) {
                divergences.add(new Divergence(
                        "missing_txn:" + key,
                        describe(expected),
                        "<missing>"));
            } else {
                compareFields(key, expected, actual, divergences);
            }

            // 5. Verify Q3 inverted lookup for every source message ID.
            for (String msgId : expected.sourceMessageIds()) {
                Optional<NormalizedTxn> viaMsg = documents.byMessageId(msgId);
                if (viaMsg.isEmpty()) {
                    divergences.add(new Divergence(
                            "missing_msg_ref:" + msgId,
                            describe(expected),
                            "<missing>"));
                } else {
                    compareFields("msg_ref:" + msgId, expected, viaMsg.get(), divergences);
                }
            }
        }

        // 2. Check for extra / phantom transactions present only in the document store.
        for (Map.Entry<String, NormalizedTxn> entry : docByKey.entrySet()) {
            if (!sqlCanonical.containsKey(entry.getKey())) {
                divergences.add(new Divergence(
                        "extra_txn:" + entry.getKey(),
                        "<missing>",
                        describe(entry.getValue())));
            }
        }

        // 3. Check for orphan MSG_REF items in the document store not backed by SQL.
        if (documents instanceof InspectableDocumentStore inspectable) {
            Set<String> expectedMsgIds = new TreeSet<>();
            for (NormalizedTxn t : sqlCanonical.values()) {
                expectedMsgIds.addAll(t.sourceMessageIds());
            }
            for (Map<String, Object> raw : inspectable.rawItems()) {
                if (SingleTableDocumentModel.ENTITY_MSG_REF.equals(raw.get("entity_type"))) {
                    Object msgIdObj = raw.get("message_id");
                    String msgId = msgIdObj instanceof String s ? s : String.valueOf(raw.get("PK"));
                    if (!expectedMsgIds.contains(msgId)) {
                        divergences.add(new Divergence(
                                "extra_msg_ref:" + msgId,
                                "<missing>",
                                String.valueOf(raw.get("txn_key"))));
                    }
                }
            }
        }

        // 4. Verify Q2 pre-aggregated categoryTotals per account.
        for (String acct : accounts) {
            Map<Category, BigDecimal> expected = sqlTotals.getOrDefault(acct, SingleTableDocumentModel.emptyTotals());
            Map<Category, BigDecimal> actual = documents.categoryTotals(acct);
            for (Category cat : Category.values()) {
                BigDecimal expVal = expected.getOrDefault(cat, BigDecimal.ZERO).setScale(2);
                BigDecimal actVal = actual.getOrDefault(cat, BigDecimal.ZERO).setScale(2);
                if (expVal.compareTo(actVal) != 0) {
                    divergences.add(new Divergence(
                            "category_total:" + acct + ":" + cat.name(),
                            expVal.toPlainString(),
                            actVal.toPlainString()));
                }
            }
        }

        divergences.sort(Comparator.comparing(Divergence::what));
        return divergences;
    }

    private static void compareFields(String prefix, NormalizedTxn expected,
                                      NormalizedTxn actual, List<Divergence> out) {
        if (!expected.accountLast4().equals(actual.accountLast4())) {
            out.add(new Divergence(prefix + ":account_last4", expected.accountLast4(), actual.accountLast4()));
        }
        String expIso = Dates.formatIso(expected.occurredAt());
        String actIso = Dates.formatIso(actual.occurredAt());
        if (!expIso.equals(actIso)) {
            out.add(new Divergence(prefix + ":occurred_at", expIso, actIso));
        }
        if (expected.direction() != actual.direction()) {
            out.add(new Divergence(prefix + ":direction", expected.direction().name(), actual.direction().name()));
        }
        if (expected.amount().compareTo(actual.amount()) != 0) {
            out.add(new Divergence(prefix + ":amount",
                    expected.amount().toPlainString(), actual.amount().toPlainString()));
        }
        if (expected.category() != actual.category()) {
            out.add(new Divergence(prefix + ":category",
                    expected.category().name(), actual.category().name()));
        }
        if (!expected.merchant().equals(actual.merchant())) {
            out.add(new Divergence(prefix + ":merchant", expected.merchant(), actual.merchant()));
        }
        List<String> expIds = expected.sourceMessageIds().stream().distinct().sorted().toList();
        List<String> actIds = actual.sourceMessageIds().stream().distinct().sorted().toList();
        if (!expIds.equals(actIds)) {
            out.add(new Divergence(prefix + ":source_message_ids",
                    String.join(",", expIds), String.join(",", actIds)));
        }
    }

    private static String describe(NormalizedTxn t) {
        return t.accountLast4() + " " + Dates.formatIso(t.occurredAt()) + " "
                + t.direction() + " " + t.amount().toPlainString() + " "
                + t.category() + " '" + t.merchant() + "' " + t.sourceMessageIds();
    }

    private record AccountMonth(String accountLast4, YearMonth month) implements Comparable<AccountMonth> {
        @Override
        public int compareTo(AccountMonth o) {
            int c = this.accountLast4.compareTo(o.accountLast4);
            return c != 0 ? c : this.month.compareTo(o.month);
        }
    }

    /** One place the two stores disagree. */
    public record Divergence(String what, String inSql, String inDocuments) {}
}
