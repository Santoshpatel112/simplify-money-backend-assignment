package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.store.SingleTableDocumentModel.QueryMetrics;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * In-memory implementation of the exact single-table DynamoDB PK/SK model.
 *
 * Uses partition map -> NavigableMap sorted by SK so:
 *  - Q1 (forAccountMonth): partition lookup + reverse SK iteration (examined == returned)
 *  - Q2 (categoryTotals):  single PK/SK GetItem (examined = 1, returned = 1)
 *  - Q3 (byMessageId):     single PK/SK GetItem (examined = 1, returned = 1)
 *
 * Used for offline unit tests, verification without Docker, and the 100k benchmark.
 * For production / docker compose execution, use {@link DynamoDbDocumentStore}.
 */
public final class InMemoryDocumentStore implements InspectableDocumentStore {

    private final Map<String, NavigableMap<String, Map<String, Object>>> table = new LinkedHashMap<>();
    private QueryMetrics lastMetrics = new QueryMetrics(0, 0);

    @Override
    public List<NormalizedTxn> forAccountMonth(String accountLast4, YearMonth month) {
        String pk = SingleTableDocumentModel.monthPk(accountLast4, month);
        NavigableMap<String, Map<String, Object>> partition = table.get(pk);
        if (partition == null || partition.isEmpty()) {
            lastMetrics = new QueryMetrics(0, 0);
            return List.of();
        }
        // Reverse order on ISO-8601 IST sort key yields newest first.
        List<NormalizedTxn> out = new ArrayList<>();
        long examined = 0;
        for (Map<String, Object> item : partition.descendingMap().values()) {
            examined++;
            if (SingleTableDocumentModel.ENTITY_TXN.equals(item.get("entity_type"))) {
                out.add(SingleTableDocumentModel.fromDocument(item));
            }
        }
        lastMetrics = new QueryMetrics(examined, out.size());
        return out;
    }

    @Override
    public Map<Category, BigDecimal> categoryTotals(String accountLast4) {
        String pk = SingleTableDocumentModel.totalsPk(accountLast4);
        Map<String, Object> item = getItem(pk, SingleTableDocumentModel.totalsSk());
        if (item == null) {
            lastMetrics = new QueryMetrics(0, 0);
            return SingleTableDocumentModel.emptyTotals();
        }
        lastMetrics = new QueryMetrics(1, 1);
        return SingleTableDocumentModel.totalsFromDocument(item);
    }

    @Override
    public Optional<NormalizedTxn> byMessageId(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            lastMetrics = new QueryMetrics(0, 0);
            return Optional.empty();
        }
        Map<String, Object> item = getItem(
                SingleTableDocumentModel.messagePk(messageId),
                SingleTableDocumentModel.messageSk());
        if (item == null) {
            lastMetrics = new QueryMetrics(0, 0);
            return Optional.empty();
        }
        lastMetrics = new QueryMetrics(1, 1);
        return Optional.of(SingleTableDocumentModel.fromDocument(item));
    }

    @Override
    public void save(NormalizedTxn txn) {
        String pk = SingleTableDocumentModel.monthPk(
                txn.accountLast4(),
                YearMonth.from(txn.occurredAt().withOffsetSameInstant(Dates.IST)));
        String sk = SingleTableDocumentModel.txnSk(txn);

        Map<String, Object> existingDoc = getItem(pk, sk);
        NormalizedTxn effective = txn;

        Map<Category, BigDecimal> totals = getTotalsInternal(txn.accountLast4());
        if (existingDoc == null) {
            totals.put(txn.category(), totals.get(txn.category()).add(txn.amount()));
        } else {
            NormalizedTxn existing = SingleTableDocumentModel.fromDocument(existingDoc);
            TreeSet<String> mergedIds = new TreeSet<>(existing.sourceMessageIds());
            mergedIds.addAll(txn.sourceMessageIds());
            String merchant = !txn.merchant().isBlank() ? txn.merchant() : existing.merchant();
            effective = new NormalizedTxn(
                    txn.accountLast4(),
                    txn.occurredAt().withOffsetSameInstant(Dates.IST),
                    txn.direction(),
                    txn.amount(),
                    txn.category(),
                    merchant,
                    new ArrayList<>(mergedIds));

            // Adjust totals strictly by delta so idempotent re-saves never double-count.
            if (existing.category() != effective.category()) {
                totals.put(existing.category(), totals.get(existing.category()).subtract(existing.amount()));
                totals.put(effective.category(), totals.get(effective.category()).add(effective.amount()));
            }
        }

        putItem(SingleTableDocumentModel.toTxnDocument(effective));
        putItem(SingleTableDocumentModel.toTotalsDocument(effective.accountLast4(), totals));
        for (String msgId : effective.sourceMessageIds()) {
            putItem(SingleTableDocumentModel.toMessageRefDocument(msgId, effective));
        }
    }

    @Override
    public List<NormalizedTxn> allTransactions() {
        List<NormalizedTxn> out = new ArrayList<>();
        for (NavigableMap<String, Map<String, Object>> partition : table.values()) {
            for (Map<String, Object> item : partition.values()) {
                if (SingleTableDocumentModel.ENTITY_TXN.equals(item.get("entity_type"))) {
                    out.add(SingleTableDocumentModel.fromDocument(item));
                }
            }
        }
        return out;
    }

    @Override
    public Set<String> knownAccounts() {
        Set<String> accounts = new TreeSet<>();
        for (NavigableMap<String, Map<String, Object>> partition : table.values()) {
            for (Map<String, Object> item : partition.values()) {
                String type = (String) item.get("entity_type");
                if (SingleTableDocumentModel.ENTITY_TXN.equals(type)
                        || SingleTableDocumentModel.ENTITY_TOTALS.equals(type)) {
                    Object acct = item.get("account_last4");
                    if (acct instanceof String s) accounts.add(s);
                }
            }
        }
        return accounts;
    }

    @Override
    public List<Map<String, Object>> rawItems() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (NavigableMap<String, Map<String, Object>> partition : table.values()) {
            for (Map<String, Object> item : partition.values()) {
                out.add(new LinkedHashMap<>(item));
            }
        }
        return out;
    }

    @Override
    public QueryMetrics lastMetrics() {
        return lastMetrics;
    }

    /** Total raw item count across all entity types (TXN + TOTALS + MSG_REF). */
    public long totalItemCount() {
        return table.values().stream().mapToLong(Map::size).sum();
    }

    // ---- Tamper helpers for ConsistencyChecker tests (simulating corruption) ----

    public void overwriteTxnDirectly(NormalizedTxn tampered) {
        putItem(SingleTableDocumentModel.toTxnDocument(tampered));
    }

    public void deleteTxnDirectly(NormalizedTxn target) {
        String pk = SingleTableDocumentModel.monthPk(
                target.accountLast4(),
                YearMonth.from(target.occurredAt().withOffsetSameInstant(Dates.IST)));
        NavigableMap<String, Map<String, Object>> partition = table.get(pk);
        if (partition != null) {
            partition.remove(SingleTableDocumentModel.txnSk(target));
        }
    }

    public void overwriteTotalsDirectly(String accountLast4, Map<Category, BigDecimal> tamperedTotals) {
        putItem(SingleTableDocumentModel.toTotalsDocument(accountLast4, tamperedTotals));
    }

    public void overwriteMessageRefDirectly(String messageId, NormalizedTxn tampered) {
        putItem(SingleTableDocumentModel.toMessageRefDocument(messageId, tampered));
    }

    public void deleteMessageRefDirectly(String messageId) {
        NavigableMap<String, Map<String, Object>> partition = table.get(SingleTableDocumentModel.messagePk(messageId));
        if (partition != null) {
            partition.remove(SingleTableDocumentModel.messageSk());
        }
    }

    private Map<Category, BigDecimal> getTotalsInternal(String accountLast4) {
        Map<String, Object> doc = getItem(
                SingleTableDocumentModel.totalsPk(accountLast4),
                SingleTableDocumentModel.totalsSk());
        return SingleTableDocumentModel.totalsFromDocument(doc);
    }

    private Map<String, Object> getItem(String pk, String sk) {
        NavigableMap<String, Map<String, Object>> partition = table.get(pk);
        return partition == null ? null : partition.get(sk);
    }

    private void putItem(Map<String, Object> item) {
        String pk = (String) item.get("PK");
        String sk = (String) item.get("SK");
        table.computeIfAbsent(pk, k -> new TreeMap<>()).put(sk, new LinkedHashMap<>(item));
    }
}
