package in.simplifymoney.ledgersync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.simplifymoney.ledgersync.ingest.IngestService;
import in.simplifymoney.ledgersync.ingest.LedgerRecord;
import in.simplifymoney.ledgersync.ingest.TransactionCategorizer;
import in.simplifymoney.ledgersync.ingest.TransactionCategorizer.Candidate;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.parse.ParsedTxn.BalanceKind;
import in.simplifymoney.ledgersync.parse.Parsers;
import in.simplifymoney.ledgersync.report.Reports;
import in.simplifymoney.ledgersync.store.InMemoryLedgerStore;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IngestAndReportsTest {

    @Test
    @SuppressWarnings("unchecked")
    void endToEndCorpusAReconcilesHonestlyWithMissing7500Debit() throws IOException {
        InMemoryLedgerStore store = new InMemoryLedgerStore();
        IngestService service = new IngestService(new Parsers(), store);
        IngestService.Stats stats = service.ingestFile(Path.of("fixtures/corpus-a.jsonl"));

        assertEquals(522, stats.messagesRead());
        assertEquals(256, stats.transactionsWritten());
        assertEquals(41, stats.messagesSkipped());
        assertEquals(256, store.count());

        // Check summary totals against corpus-a-totals.json
        Map<String, Object> summary = Reports.summary(store.all());
        Map<String, Object> accts = (Map<String, Object>) summary.get("accounts");

        Map<String, Object> a4821 = (Map<String, Object>) accts.get("4821");
        assertEquals("79568.38", a4821.get("spend")); // 87068.38 - 7500.00 missing debit
        assertEquals("101340.83", a4821.get("income"));
        assertEquals(52, a4821.get("micro_count"));
        assertEquals("2357.51", a4821.get("micro_total"));
        assertEquals("25000.00", a4821.get("transferred_out"));
        assertEquals("6000.00", a4821.get("transferred_in"));

        Map<String, Object> a9075 = (Map<String, Object>) accts.get("9075");
        assertEquals("39058.11", a9075.get("spend"));
        assertEquals("41450.33", a9075.get("income"));
        assertEquals(45, a9075.get("micro_count"));
        assertEquals("2086.34", a9075.get("micro_total"));
        assertEquals("6000.00", a9075.get("transferred_out"));
        assertEquals("25000.00", a9075.get("transferred_in"));

        // Credit card 3310 has 20 txns and must NOT trigger Avl Limit discrepancies.
        long cardCount = store.all().stream().filter(t -> "3310".equals(t.accountLast4())).count();
        assertEquals(20, cardCount);

        Map<String, Object> recon = Reports.reconciliationFromRecords(store.allRecords());
        List<Map<String, Object>> discrepancies = (List<Map<String, Object>>) recon.get("discrepancies");
        assertEquals(1, discrepancies.size());
        assertEquals("4821", discrepancies.get(0).get("account_last4"));
        assertEquals("7500.00", discrepancies.get(0).get("amount"));
        assertEquals("2026-07-29T17:06:00+05:30", discrepancies.get(0).get("occurred_at"));
    }

    @Test
    void reIngestingSameCorpusIsIdempotent() throws IOException {
        InMemoryLedgerStore store = new InMemoryLedgerStore();
        IngestService service = new IngestService(new Parsers(), store);

        IngestService.Stats first = service.ingestFile(Path.of("fixtures/corpus-a.jsonl"));
        List<NormalizedTxn> snapshot = List.copyOf(store.all());
        IngestService.Stats second = service.ingestFile(Path.of("fixtures/corpus-a.jsonl"));

        assertEquals(256, first.transactionsWritten());
        assertEquals(0, second.transactionsWritten());
        assertEquals(snapshot, store.all());
    }

    @Test
    void categorizerHandlesTransfersDecoysAndMicroBoundary() {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 7, 21, 13, 14, 0, 0, Dates.IST);
        List<LedgerRecord> out = TransactionCategorizer.categorize(List.of(
                new Candidate("4821", t0, Direction.DEBIT, new BigDecimal("12000.00"),
                        "IMPS/P2A/PARAG KAPOOR", List.of("m1"), null, BalanceKind.ACCOUNT_BALANCE),
                new Candidate("9075", t0.plusMinutes(2), Direction.CREDIT, new BigDecimal("12000.00"),
                        "IMPS/P2A/PARAG KAPOOR", List.of("m2"), null, BalanceKind.ACCOUNT_BALANCE),
                // Decoy same-day, same-amount debit with no matching credit leg
                new Candidate("4821", t0.plusHours(5), Direction.DEBIT, new BigDecimal("12000.00"),
                        "IMPS/P2A/RAHUL SHARMA", List.of("m3"), null, BalanceKind.ACCOUNT_BALANCE),
                // UPI without slash <= 100 -> MICRO
                new Candidate("9075", t0.plusMinutes(5), Direction.DEBIT, new BigDecimal("0.50"),
                        "UPI MANDATE VERIFY", List.of("m4"), null, BalanceKind.ACCOUNT_BALANCE),
                // Exact 100.00 boundary -> MICRO
                new Candidate("9075", t0.plusMinutes(6), Direction.DEBIT, new BigDecimal("100.00"),
                        "UPI/AUTO", List.of("m5"), null, BalanceKind.ACCOUNT_BALANCE),
                // Just above threshold -> SPEND
                new Candidate("9075", t0.plusMinutes(7), Direction.DEBIT, new BigDecimal("100.01"),
                        "UPI/AUTO", List.of("m6"), null, BalanceKind.ACCOUNT_BALANCE),
                // Non-UPI <= 100 -> SPEND
                new Candidate("4821", t0.plusMinutes(8), Direction.DEBIT, new BigDecimal("99.99"),
                        "BIGBASKET", List.of("m7"), null, BalanceKind.ACCOUNT_BALANCE),
                // Unmatched external self credit -> INCOME
                new Candidate("9075", t0.plusMinutes(9), Direction.CREDIT, new BigDecimal("18000.00"),
                        "NEFT INWARD SELF", List.of("m8"), null, BalanceKind.ACCOUNT_BALANCE)
        ));

        assertEquals(Category.TRANSFER, find(out, "m1").category());
        assertEquals(Category.TRANSFER, find(out, "m2").category());
        assertEquals(Category.SPEND, find(out, "m3").category());
        assertEquals(Category.MICRO, find(out, "m4").category());
        assertEquals(Category.MICRO, find(out, "m5").category());
        assertEquals(Category.SPEND, find(out, "m6").category());
        assertEquals(Category.SPEND, find(out, "m7").category());
        assertEquals(Category.INCOME, find(out, "m8").category());
    }

    @Test
    @SuppressWarnings("unchecked")
    void reconciliationDetectsMissingCreditAndDebitWithoutCascading() {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 7, 1, 10, 0, 0, 0, Dates.IST);
        List<LedgerRecord> records = List.of(
                new LedgerRecord(txn("4821", t0, Direction.CREDIT, "100.00", Category.INCOME, "m1"),
                        new BigDecimal("1000.00"), BalanceKind.ACCOUNT_BALANCE),
                // Missing debit of 200.00 before this txn
                new LedgerRecord(txn("4821", t0.plusHours(1), Direction.DEBIT, "50.00", Category.SPEND, "m2"),
                        new BigDecimal("750.00"), BalanceKind.ACCOUNT_BALANCE),
                // Missing credit of 500.00 before this txn
                new LedgerRecord(txn("4821", t0.plusHours(2), Direction.DEBIT, "25.00", Category.SPEND, "m3"),
                        new BigDecimal("1225.00"), BalanceKind.ACCOUNT_BALANCE),
                // Exact match after anchor reset
                new LedgerRecord(txn("4821", t0.plusHours(3), Direction.DEBIT, "25.00", Category.SPEND, "m4"),
                        new BigDecimal("1200.00"), BalanceKind.ACCOUNT_BALANCE)
        );
        Map<String, Object> recon = Reports.reconciliationFromRecords(records);
        List<Map<String, Object>> disc = (List<Map<String, Object>>) recon.get("discrepancies");
        assertEquals(2, disc.size());
        assertEquals("200.00", disc.get(0).get("amount"));
        assertTrue(((String) disc.get(0).get("note")).contains("drop"));
        assertEquals("500.00", disc.get(1).get("amount"));
        assertTrue(((String) disc.get(1).get("note")).contains("increase"));
    }

    @Test
    void handlesEmptyCorpusAndRejectsMalformedJsonLine(@TempDir Path tmp) throws IOException {
        Path empty = tmp.resolve("empty.jsonl");
        Files.writeString(empty, "\n   \n");
        InMemoryLedgerStore store = new InMemoryLedgerStore();
        IngestService.Stats stats = new IngestService(new Parsers(), store).ingestFile(empty);
        assertEquals(0, stats.messagesRead());
        assertEquals(0, store.count());

        Path bad = tmp.resolve("bad.jsonl");
        Files.writeString(bad, "{\"message_id\":\"m1\"}\n");
        assertThrows(IllegalArgumentException.class,
                () -> new IngestService(new Parsers(), store).ingestFile(bad));
    }

    @Test
    void overlappingCorporaMergeEvidenceAndPairCrossBatchTransfers() {
        InMemoryLedgerStore store = new InMemoryLedgerStore();
        IngestService service = new IngestService(new Parsers(), store);

        // Batch 1: outgoing leg SMS only
        var batch1 = List.of(
                new in.simplifymoney.ledgersync.model.RawMessage("m-sms-1", "sms", "AD-HDFCBK-S",
                        OffsetDateTime.parse("2026-08-01T14:22:00+05:30"), "dev-1",
                        "Sent INR 5,000\nTo: IMPS/P2A/PARAG KAPOOR\nOn: 01 Aug 26 14:21\nA/c: XX4821\nAvailable Balance: INR 53768.76\n-HDFC Bank"));
        assertEquals(1, service.ingestMessages(batch1).transactionsWritten());
        assertEquals(Category.SPEND, store.all().get(0).category());

        // Batch 2: email duplicate of outgoing leg + matching incoming leg on 9075
        var batch2 = List.of(
                new in.simplifymoney.ledgersync.model.RawMessage("m-eml-1", "email", "alerts@hdfcbank.net",
                        OffsetDateTime.parse("2026-08-01T14:25:00+05:30"), "dev-1",
                        "Date: Sat, 01 Aug 2026 14:21:00 +0530\nSubject: Transaction alert on your account\n\n"
                                + "Dear Customer,\n\nYour account ending 4821 has been debited with INR 5,000.\n"
                                + "Merchant / Remarks: IMPS/P2A/PARAG KAPOOR\nTransaction reference: 1111222233\n"),
                new in.simplifymoney.ledgersync.model.RawMessage("m-sms-2", "sms", "VM-ICICIB-T",
                        OffsetDateTime.parse("2026-08-01T14:23:00+05:30"), "dev-1",
                        "ICICI Bank Acct XX9075 Cr INR 5,000 on 01-Aug-2026 14:22; IMPS/P2A/PARAG KAPOOR ref no 9999888877. BalAvl Rs 52,928.02"));

        assertEquals(1, service.ingestMessages(batch2).transactionsWritten());
        assertEquals(2, store.count());

        NormalizedTxn legOut = find(store.allRecords(), "m-sms-1");
        NormalizedTxn legIn = find(store.allRecords(), "m-sms-2");
        assertEquals(Category.TRANSFER, legOut.category());
        assertEquals(Category.TRANSFER, legIn.category());
        assertEquals(List.of("m-eml-1", "m-sms-1"), legOut.sourceMessageIds());
    }

    @Test
    @SuppressWarnings("unchecked")
    void creditCardAvlLimitNeverCreatesReconciliationDiscrepancies() {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 7, 3, 11, 51, 0, 0, Dates.IST);
        List<LedgerRecord> records = List.of(
                new LedgerRecord(txn("3310", t0, Direction.DEBIT, "1249.99", Category.SPEND, "c1"),
                        new BigDecimal("196250.03"), BalanceKind.CREDIT_LIMIT),
                new LedgerRecord(txn("3310", t0.plusDays(1), Direction.DEBIT, "47.33", Category.SPEND, "c2"),
                        new BigDecimal("199858.01"), BalanceKind.CREDIT_LIMIT));
        Map<String, Object> recon = Reports.reconciliationFromRecords(records);
        assertTrue(((List<Object>) recon.get("discrepancies")).isEmpty());
    }

    private static NormalizedTxn find(List<LedgerRecord> records, String msgId) {
        return records.stream()
                .map(LedgerRecord::txn)
                .filter(t -> t.sourceMessageIds().contains(msgId))
                .findFirst()
                .orElseThrow();
    }

    private static NormalizedTxn txn(String acct, OffsetDateTime at, Direction dir,
                                     String amt, Category cat, String msgId) {
        return new NormalizedTxn(acct, at, dir, new BigDecimal(amt), cat, "TEST", List.of(msgId));
    }
}
