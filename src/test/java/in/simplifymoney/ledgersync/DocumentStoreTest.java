package in.simplifymoney.ledgersync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.store.DocumentStoreBenchmark;
import in.simplifymoney.ledgersync.store.InMemoryDocumentStore;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class DocumentStoreTest {

    @Test
    void servesAllThreeQueriesDirectlyAndUpdatesTotalsIdempotently() {
        InMemoryDocumentStore store = new InMemoryDocumentStore();
        OffsetDateTime t1 = OffsetDateTime.of(2026, 7, 1, 10, 0, 0, 0, Dates.IST);
        OffsetDateTime t2 = OffsetDateTime.of(2026, 7, 15, 18, 30, 0, 0, Dates.IST);
        OffsetDateTime t3 = OffsetDateTime.of(2026, 8, 2, 9, 0, 0, 0, Dates.IST);

        NormalizedTxn a = new NormalizedTxn("4821", t1, Direction.DEBIT,
                new BigDecimal("250.00"), Category.SPEND, "SWIGGY", List.of("m-1"));
        NormalizedTxn b = new NormalizedTxn("4821", t2, Direction.DEBIT,
                new BigDecimal("20.00"), Category.MICRO, "UPI/TEA", List.of("m-2"));
        NormalizedTxn c = new NormalizedTxn("4821", t3, Direction.CREDIT,
                new BigDecimal("1000.00"), Category.INCOME, "REFUND", List.of("m-3"));

        store.save(a);
        store.save(b);
        store.save(c);
        // Re-save with an additional source message ID: must NOT double-count totals.
        store.save(new NormalizedTxn("4821", t1, Direction.DEBIT,
                new BigDecimal("250.00"), Category.SPEND, "SWIGGY", List.of("m-1b")));

        // Q1: newest first within July 2026
        List<NormalizedTxn> july = store.forAccountMonth("4821", YearMonth.of(2026, 7));
        assertEquals(2, july.size());
        assertEquals(t2, july.get(0).occurredAt());
        assertEquals(t1, july.get(1).occurredAt());
        assertEquals(List.of("m-1", "m-1b"), july.get(1).sourceMessageIds());
        assertEquals(2, store.lastMetrics().examined());
        assertEquals(2, store.lastMetrics().returned());

        // Q2: running totals per category (no double count!)
        Map<Category, BigDecimal> totals = store.categoryTotals("4821");
        assertEquals(new BigDecimal("250.00"), totals.get(Category.SPEND));
        assertEquals(new BigDecimal("20.00"), totals.get(Category.MICRO));
        assertEquals(new BigDecimal("1000.00"), totals.get(Category.INCOME));
        assertEquals(new BigDecimal("0.00"), totals.get(Category.TRANSFER));
        assertEquals(1, store.lastMetrics().examined());
        assertEquals(1, store.lastMetrics().returned());

        // Q3: direct lookup by either original or merged messageId
        Optional<NormalizedTxn> hit = store.byMessageId("m-1b");
        assertTrue(hit.isPresent());
        assertEquals(new BigDecimal("250.00"), hit.get().amount());
        assertEquals(1, store.lastMetrics().examined());
        assertEquals(1, store.lastMetrics().returned());

        assertTrue(store.byMessageId("does-not-exist").isEmpty());
    }

    @Test
    void benchmarkAtScaleShowsExactIndexEfficiency() {
        DocumentStoreBenchmark.BenchmarkResult res = DocumentStoreBenchmark.run(10_000);
        assertEquals(res.q1AccountMonth().returned(), res.q1AccountMonth().examined());
        assertEquals(1, res.q2CategoryTotals().examined());
        assertEquals(1, res.q2CategoryTotals().returned());
        assertEquals(1, res.q3ByMessageId().examined());
        assertEquals(1, res.q3ByMessageId().returned());
    }
}
