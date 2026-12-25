package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.ingest.IngestService;
import in.simplifymoney.ledgersync.json.Json;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Parsers;
import in.simplifymoney.ledgersync.report.Reports;
import in.simplifymoney.ledgersync.store.InMemoryLedgerStore;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Runs the whole pipeline in memory against fixtures/corpus-a.jsonl and prints
 * what it produced next to what fixtures/corpus-a-totals.json says it should
 * have produced.
 *
 * No database, no network, no test framework. `./gradlew selfCheck`.
 */
public final class SelfCheck {

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Path corpus = Path.of(args.length > 0 ? args[0] : "fixtures/corpus-a.jsonl");
        Path totals = Path.of(args.length > 1 ? args[1] : "fixtures/corpus-a-totals.json");

        InMemoryLedgerStore store = new InMemoryLedgerStore();
        IngestService ingest = new IngestService(new Parsers(), store);
        IngestService.Stats stats = ingest.ingestFile(corpus);

        System.out.println("INGEST");
        System.out.printf("  messages read        %d%n", stats.messagesRead());
        System.out.printf("  transactions written %d%n", stats.transactionsWritten());
        System.out.printf("  messages skipped     %d%n", stats.messagesSkipped());

        List<NormalizedTxn> ledger = store.all();
        Map<Category, BigDecimal> cats = Reports.byCategory(ledger);
        System.out.println("\nBY CATEGORY");
        cats.forEach((c, v) -> System.out.printf("  %-9s %12s%n", c, v.toPlainString()));

        Map<String, Object> summaryDoc = Reports.summary(ledger);
        Map<String, Object> summaryAccts = (Map<String, Object>) summaryDoc.get("accounts");

        Map<String, Object> want = Json.parseObject(Files.readString(totals));
        Map<String, Object> accounts = (Map<String, Object>) want.get("accounts");

        System.out.println("\nAGAINST fixtures/corpus-a-totals.json");
        System.out.printf("  transactions   expected %s, produced %d%n",
                want.get("transactions_expected"), ledger.size());

        for (Map.Entry<String, Object> e : accounts.entrySet()) {
            String acct = e.getKey();
            Map<String, Object> a = (Map<String, Object>) e.getValue();
            Map<String, Object> got = (Map<String, Object>) summaryAccts.getOrDefault(acct, Map.of());
            BigDecimal opening = new BigDecimal((String) a.get("opening_balance"));
            BigDecimal closing = new BigDecimal((String) a.get("closing_balance"));

            BigDecimal running = opening;
            long n = 0;
            for (NormalizedTxn t : ledger) {
                if (!t.accountLast4().equals(acct)) continue;
                n++;
                running = switch (t.direction()) {
                    case DEBIT -> running.subtract(t.amount());
                    case CREDIT -> running.add(t.amount());
                };
            }
            System.out.printf("  **%s  txns %d (expected %s)%n",
                    acct, n, a.get("transactions_expected"));
            System.out.printf("           balance from ledger %s, bank says %s, difference %s%n",
                    running.toPlainString(), closing.toPlainString(),
                    running.subtract(closing).toPlainString());
            System.out.printf("           spend=%s (exp %s)  income=%s (exp %s)%n",
                    got.get("spend"), a.get("spend"), got.get("income"), a.get("income"));
            System.out.printf("           micro=%s/%s (exp %s/%s)  xfer_out=%s (exp %s)  xfer_in=%s (exp %s)%n",
                    got.get("micro_count"), got.get("micro_total"),
                    a.get("micro_count"), a.get("micro_total"),
                    got.get("transferred_out"), a.get("transferred_out"),
                    got.get("transferred_in"), a.get("transferred_in"));
        }

        Map<String, Object> recon = Reports.reconciliationFromRecords(store.allRecords());
        List<Object> disc = (List<Object>) recon.get("discrepancies");
        System.out.printf("%nRECONCILIATION (%d discrepancy/discrepancies)%n", disc.size());
        for (Object item : disc) {
            Map<String, Object> d = (Map<String, Object>) item;
            System.out.printf("  **%s at %s amount=%s  %s%n",
                    d.get("account_last4"), d.get("occurred_at"), d.get("amount"), d.get("note"));
        }
    }
}
