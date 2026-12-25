package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.store.SingleTableDocumentModel.QueryMetrics;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Measures examined vs returned items for Q1, Q2, and Q3 on the single-table
 * document model at 100,000 transactions (default).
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
            String acct = accounts[i % accounts.length];
            OffsetDateTime at = start.plusMinutes(i * 10L);
            Direction dir = (i % 10 == 0) ? Direction.CREDIT : Direction.DEBIT;
            Category cat = (i % 10 == 0) ? Category.INCOME
                    : (i % 5 == 0) ? Category.MICRO
                    : (i % 20 == 1) ? Category.TRANSFER
                    : Category.SPEND;
            BigDecimal amt = BigDecimal.valueOf(1000L + (i % 50000), 2);
            String msgId = "m-bench-" + i;
            store.save(new NormalizedTxn(acct, at, dir, amt, cat, "MERCHANT-" + (i % 25), List.of(msgId)));
        }

        // Q1: one account, one month, newest first
        YearMonth targetMonth = YearMonth.of(2025, 6);
        store.forAccountMonth("4821", targetMonth);
        QueryMetrics q1 = store.lastMetrics();

        // Q2: running totals per category for one account
        Map<Category, BigDecimal> totals = store.categoryTotals("4821");
        if (totals.isEmpty()) throw new IllegalStateException("expected totals");
        QueryMetrics q2 = store.lastMetrics();

        // Q3: exact transaction lookup by messageId
        Optional<NormalizedTxn> found = store.byMessageId("m-bench-" + (totalTransactions / 2));
        if (found.isEmpty()) throw new IllegalStateException("expected message lookup hit");
        QueryMetrics q3 = store.lastMetrics();

        return new BenchmarkResult(totalTransactions, store.totalItemCount(), q1, q2, q3);
    }

    public static void main(String[] args) {
        int count = args.length > 0 ? Integer.parseInt(args[0]) : 100_000;
        BenchmarkResult r = run(count);
        System.out.println("SINGLE-TABLE DOCUMENT MODEL BENCHMARK (InMemoryDocumentStore simulation)");
        System.out.printf("  Transactions loaded : %,d%n", r.transactionsLoaded());
        System.out.printf("  Total table items   : %,d (TXN + TOTALS + MSG_REF)%n", r.totalItems());
        System.out.printf("  Q1 forAccountMonth  : examined=%,d  returned=%,d%n",
                r.q1AccountMonth().examined(), r.q1AccountMonth().returned());
        System.out.printf("  Q2 categoryTotals   : examined=%,d  returned=%,d%n",
                r.q2CategoryTotals().examined(), r.q2CategoryTotals().returned());
        System.out.printf("  Q3 byMessageId      : examined=%,d  returned=%,d%n",
                r.q3ByMessageId().examined(), r.q3ByMessageId().returned());
    }
}
