package in.simplifymoney.ledgersync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.simplifymoney.ledgersync.ingest.IngestService;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.parse.Parsers;
import in.simplifymoney.ledgersync.store.Backfill;
import in.simplifymoney.ledgersync.store.ConsistencyChecker;
import in.simplifymoney.ledgersync.store.ConsistencyChecker.Divergence;
import in.simplifymoney.ledgersync.store.DocumentStore;
import in.simplifymoney.ledgersync.store.InMemoryDocumentStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SqlBackfillAndConsistencyTest {

    @Test
    void sqlIngestPreservesLegacyRowsAndIsIdempotent(@TempDir Path tmp) throws IOException {
        try (SqlLedgerStore sql = new SqlLedgerStore(tmp.resolve("ledger"))) {
            sql.migrate(Path.of("db/migration"));
            assertEquals(15, sql.countByOrigin("legacy"));

            IngestService ingest = new IngestService(new Parsers(), sql);
            IngestService.Stats first = ingest.ingestFile(Path.of("fixtures/corpus-a.jsonl"));
            IngestService.Stats second = ingest.ingestFile(Path.of("fixtures/corpus-a.jsonl"));

            assertEquals(256, first.transactionsWritten());
            assertEquals(0, second.transactionsWritten());
            assertEquals(15, sql.countByOrigin("legacy"));
            assertEquals(256, sql.countByOrigin("ingest"));
        }
    }

    @Test
    void backfillDeduplicatesLegacySqlAndRecoversFromPartialFailure(@TempDir Path tmp) {
        try (SqlLedgerStore sql = new SqlLedgerStore(tmp.resolve("ledger"))) {
            sql.migrate(Path.of("db/migration"));
            // V2__seed.sql has 15 rows with duplicates (SWIGGY x3, MYNTRA x2, CHAIWALA x2, BIGBASKET x2 = 10 unique).
            InMemoryDocumentStore target = new InMemoryDocumentStore();
            AtomicInteger saves = new AtomicInteger();

            DocumentStore flakyTarget = new DocumentStore() {
                @Override
                public List<NormalizedTxn> forAccountMonth(String acct, YearMonth m) {
                    return target.forAccountMonth(acct, m);
                }

                @Override
                public Map<Category, BigDecimal> categoryTotals(String acct) {
                    return target.categoryTotals(acct);
                }

                @Override
                public Optional<NormalizedTxn> byMessageId(String messageId) {
                    return target.byMessageId(messageId);
                }

                @Override
                public void save(NormalizedTxn txn) {
                    if (saves.incrementAndGet() == 5) {
                        throw new RuntimeException("simulated network failure");
                    }
                    target.save(txn);
                }
            };

            assertThrows(RuntimeException.class, () -> new Backfill(sql, flakyTarget).run());
            assertEquals(4, target.allTransactions().size());

            // Retry after partial failure: skips the 4 already written, writes the remaining 6.
            Backfill.Result retry = new Backfill(sql, target).run();
            assertEquals(15, retry.read());
            assertEquals(6, retry.written());
            assertEquals(9, retry.skipped()); // 5 SQL duplicates + 4 already-synced rows
            assertEquals(10, target.allTransactions().size());

            // Third run: 0 written, all 15 skipped.
            Backfill.Result third = new Backfill(sql, target).run();
            assertEquals(15, third.read());
            assertEquals(0, third.written());
            assertEquals(15, third.skipped());

            // ConsistencyChecker reports zero divergences on the clean backfilled store.
            List<Divergence> divs = new ConsistencyChecker(sql, target).check();
            assertTrue(divs.isEmpty(), "expected no divergences, got: " + divs);
        }
    }

    @Test
    void consistencyCheckerDetectsEveryKindOfTampering(@TempDir Path tmp) {
        try (SqlLedgerStore sql = new SqlLedgerStore(tmp.resolve("ledger"))) {
            sql.migrate(Path.of("db/migration"));
            InMemoryDocumentStore docs = new InMemoryDocumentStore();
            new Backfill(sql, docs).run();
            assertTrue(new ConsistencyChecker(sql, docs).check().isEmpty());

            NormalizedTxn sample = docs.allTransactions().get(0);

            // 1. Tamper merchant in TXN document
            docs.overwriteTxnDirectly(new NormalizedTxn(
                    sample.accountLast4(), sample.occurredAt(), sample.direction(),
                    sample.amount(), sample.category(), "TAMPERED MERCHANT", sample.sourceMessageIds()));
            assertHasDivergence(sql, docs, ":merchant");

            // Restore and 2. Tamper categoryTotals directly
            docs.overwriteTxnDirectly(sample);
            Map<Category, BigDecimal> badTotals = new EnumMap<>(docs.categoryTotals(sample.accountLast4()));
            badTotals.put(Category.SPEND, badTotals.get(Category.SPEND).add(new BigDecimal("1.00")));
            docs.overwriteTotalsDirectly(sample.accountLast4(), badTotals);
            assertHasDivergence(sql, docs, "category_total:" + sample.accountLast4() + ":SPEND");

            // Restore and 3. Delete a transaction
            new Backfill(sql, docs).run();
            badTotals.put(Category.SPEND, badTotals.get(Category.SPEND).subtract(new BigDecimal("1.00")));
            docs.overwriteTotalsDirectly(sample.accountLast4(), badTotals);
            docs.deleteTxnDirectly(sample);
            assertHasDivergence(sql, docs, "missing_txn:");

            // Restore and 4. Inject a phantom transaction on a brand-new account
            docs.overwriteTxnDirectly(sample);
            NormalizedTxn phantom = new NormalizedTxn("9999",
                    OffsetDateTime.of(2026, 7, 1, 12, 0, 0, 0, Dates.IST),
                    Direction.DEBIT, new BigDecimal("500.00"), Category.SPEND, "PHANTOM", List.of("m-ghost"));
            docs.overwriteTxnDirectly(phantom);
            assertHasDivergence(sql, docs, "extra_txn:9999|");

            // Clean phantom and 5. Delete a byMessageId lookup reference
            docs.deleteTxnDirectly(phantom);
            String msgId = sample.sourceMessageIds().get(0);
            docs.deleteMessageRefDirectly(msgId);
            assertHasDivergence(sql, docs, "missing_msg_ref:" + msgId);

            // 6. Tamper a byMessageId lookup payload
            docs.overwriteMessageRefDirectly(msgId, new NormalizedTxn(
                    sample.accountLast4(), sample.occurredAt(), sample.direction(),
                    sample.amount(), Category.TRANSFER, sample.merchant(), sample.sourceMessageIds()));
            assertHasDivergence(sql, docs, "msg_ref:" + msgId + ":category");

            // 7. Tamper transaction amount (shifts natural key -> reports missing_txn + extra_txn + total diff)
            docs.overwriteMessageRefDirectly(msgId, sample);
            docs.deleteTxnDirectly(sample);
            NormalizedTxn wrongAmount = new NormalizedTxn(
                    sample.accountLast4(), sample.occurredAt(), sample.direction(),
                    sample.amount().add(new BigDecimal("10.00")), sample.category(),
                    sample.merchant(), sample.sourceMessageIds());
            docs.overwriteTxnDirectly(wrongAmount);
            assertHasDivergence(sql, docs, "missing_txn:");
            assertHasDivergence(sql, docs, "extra_txn:");

            // 8. Tamper transaction direction
            docs.deleteTxnDirectly(wrongAmount);
            Direction flipped = sample.direction() == Direction.DEBIT ? Direction.CREDIT : Direction.DEBIT;
            NormalizedTxn wrongDir = new NormalizedTxn(
                    sample.accountLast4(), sample.occurredAt(), flipped,
                    sample.amount(), sample.category(), sample.merchant(), sample.sourceMessageIds());
            docs.overwriteTxnDirectly(wrongDir);
            assertHasDivergence(sql, docs, "extra_txn:");

            // 9. Inject an orphan MSG_REF not backed by any SQL transaction
            docs.deleteTxnDirectly(wrongDir);
            docs.overwriteTxnDirectly(sample);
            docs.overwriteMessageRefDirectly("m-orphan-999", sample);
            assertHasDivergence(sql, docs, "extra_msg_ref:m-orphan-999");
        }
    }

    private static void assertHasDivergence(SqlLedgerStore sql, InMemoryDocumentStore docs, String needle) {
        List<Divergence> divs = new ConsistencyChecker(sql, docs).check();
        assertFalse(divs.isEmpty(), "expected divergence containing " + needle);
        assertTrue(divs.stream().anyMatch(d -> d.what().contains(needle)),
                "expected divergence containing '" + needle + "', got: " + divs);
    }
}
