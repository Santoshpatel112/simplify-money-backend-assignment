package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.store.SingleTableDocumentModel.QueryMetrics;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Measures examined vs returned items for Q1, Q2, and Q3 on the single-table
 * document model at 100,000 transactions (default).
 *
 * Supports both in-memory simulation and live DynamoDB (DynamoDB Local or AWS)
 * via --dynamodb, reporting DynamoDB's real ScannedCount and Count.
 */
public final class DocumentStoreBenchmark {

    private DocumentStoreBenchmark() {}

    public record BenchmarkResult(
            int transactionsLoaded,
            long totalItems,
            QueryMetrics q1AccountMonth,
            QueryMetrics q2CategoryTotals,
            QueryMetrics q3ByMessageId) {}

    public static BenchmarkResult run(int totalTransactions) {
        InMemoryDocumentStore store = new InMemoryDocumentStore();
        String[] accounts = {"4821", "9075", "3310", "1122"};
        OffsetDateTime start = OffsetDateTime.of(2025, 1, 1, 9, 0, 0, 0, Dates.IST);

        for (int i = 0; i < totalTransactions; i++) {
            store.save(syntheticTxn(accounts, start, i));
        }

        return measureQueries(store, totalTransactions, store.totalItemCount());
    }

    /**
     * Loads {@code totalTransactions} transactions (2 * N + 4 items) into a clean
     * DynamoDB table using BatchWriteItem, then runs Q1, Q2, Q3 and records
     * DynamoDB's wire-level ScannedCount and Count.
     */
    public static BenchmarkResult runAgainstDynamoDb(int totalTransactions, String endpoint, String tableName) {
        DynamoDbDocumentStore store = new DynamoDbDocumentStore(
                endpoint, tableName, "ap-south-1", "local", "local");
        store.deleteTableIfExists();
        store.ensureTableExists();

        String[] accounts = {"4821", "9075", "3310", "1122"};
        OffsetDateTime start = OffsetDateTime.of(2025, 1, 1, 9, 0, 0, 0, Dates.IST);

        Map<String, Map<Category, BigDecimal>> totalsByAccount = new LinkedHashMap<>();
        for (String acct : accounts) {
            totalsByAccount.put(acct, new EnumMap<>(SingleTableDocumentModel.emptyTotals()));
        }

        List<Map<String, Object>> buffer = new ArrayList<>(500);
        long totalItems = 0;
        for (int i = 0; i < totalTransactions; i++) {
            NormalizedTxn txn = syntheticTxn(accounts, start, i);
            Map<Category, BigDecimal> acctTotals = totalsByAccount.get(txn.accountLast4());
            acctTotals.put(txn.category(), acctTotals.get(txn.category()).add(txn.amount()));

            buffer.add(SingleTableDocumentModel.toTxnDocument(txn));
            buffer.add(SingleTableDocumentModel.toMessageRefDocument(txn.sourceMessageIds().get(0), txn));
            totalItems += 2;

            if (buffer.size() >= 500) {
                store.batchPutDocuments(buffer);
                buffer.clear();
            }
        }
        for (Map.Entry<String, Map<Category, BigDecimal>> e : totalsByAccount.entrySet()) {
            buffer.add(SingleTableDocumentModel.toTotalsDocument(e.getKey(), e.getValue()));
            totalItems++;
        }
        if (!buffer.isEmpty()) {
            store.batchPutDocuments(buffer);
            buffer.clear();
        }

        return measureQueries(store, totalTransactions, totalItems);
    }

    private static NormalizedTxn syntheticTxn(String[] accounts, OffsetDateTime start, int i) {
        String acct = accounts[i % accounts.length];
        OffsetDateTime at = start.plusMinutes(i * 10L);
        Direction dir = (i % 10 == 0) ? Direction.CREDIT : Direction.DEBIT;
        Category cat = (i % 10 == 0) ? Category.INCOME
                : (i % 5 == 0) ? Category.MICRO
                : (i % 20 == 1) ? Category.TRANSFER
                : Category.SPEND;
        BigDecimal amt = BigDecimal.valueOf(1000L + (i % 50000), 2);
        String msgId = "m-bench-" + i;
        return new NormalizedTxn(acct, at, dir, amt, cat, "MERCHANT-" + (i % 25), List.of(msgId));
    }

    private static BenchmarkResult measureQueries(InspectableDocumentStore store,
                                                  int totalTransactions, long totalItems) {
        // Q1: one account, one month, newest first
        YearMonth targetMonth = totalTransactions >= 30_000 ? YearMonth.of(2025, 6) : YearMonth.of(2025, 2);
        List<NormalizedTxn> monthTxns = store.forAccountMonth("4821", targetMonth);
        if (monthTxns.isEmpty()) throw new IllegalStateException("expected month transactions");
        QueryMetrics q1 = store.lastMetrics();

        // Q2: running totals per category for one account
        Map<Category, BigDecimal> totals = store.categoryTotals("4821");
        if (totals.isEmpty()) throw new IllegalStateException("expected totals");
        QueryMetrics q2 = store.lastMetrics();

        // Q3: exact transaction lookup by messageId
        Optional<NormalizedTxn> found = store.byMessageId("m-bench-" + (totalTransactions / 2));
        if (found.isEmpty()) throw new IllegalStateException("expected message lookup hit");
        QueryMetrics q3 = store.lastMetrics();

        return new BenchmarkResult(totalTransactions, totalItems, q1, q2, q3);
    }

    public static void main(String[] args) {
        int count = 100_000;
        boolean useDynamo = false;
        for (String arg : args) {
            if ("--dynamodb".equals(arg)) {
                useDynamo = true;
            } else if (!arg.startsWith("--")) {
                count = Integer.parseInt(arg);
            }
        }

        BenchmarkResult r;
        String mode;
        if (useDynamo) {
            String endpoint = System.getenv().getOrDefault("DYNAMODB_ENDPOINT", "http://localhost:8000");
            String table = System.getenv().getOrDefault("DYNAMODB_BENCH_TABLE", "ledger_sync_bench");
            r = runAgainstDynamoDb(count, endpoint, table);
            mode = "LIVE DynamoDB (" + endpoint + ", table=" + table + ")";
        } else {
            r = run(count);
            mode = "InMemoryDocumentStore simulation";
        }

        System.out.println("SINGLE-TABLE DOCUMENT MODEL BENCHMARK (" + mode + ")");
        System.out.printf("  Transactions loaded : %,d%n", r.transactionsLoaded());
        System.out.printf("  Total table items   : %,d (TXN + TOTALS + MSG_REF)%n", r.totalItems());
        System.out.printf("  Q1 forAccountMonth  : ScannedCount/examined=%,d  Count/returned=%,d%n",
                r.q1AccountMonth().examined(), r.q1AccountMonth().returned());
        System.out.printf("  Q2 categoryTotals   : ScannedCount/examined=%,d  Count/returned=%,d%n",
                r.q2CategoryTotals().examined(), r.q2CategoryTotals().returned());
        System.out.printf("  Q3 byMessageId      : ScannedCount/examined=%,d  Count/returned=%,d%n",
                r.q3ByMessageId().examined(), r.q3ByMessageId().returned());
    }
}
