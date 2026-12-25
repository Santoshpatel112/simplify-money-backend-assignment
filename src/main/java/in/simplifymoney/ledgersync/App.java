package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.ingest.IngestService;
import in.simplifymoney.ledgersync.ingest.LedgerRecord;
import in.simplifymoney.ledgersync.json.Json;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Parsers;
import in.simplifymoney.ledgersync.report.Reports;
import in.simplifymoney.ledgersync.store.Backfill;
import in.simplifymoney.ledgersync.store.ConsistencyChecker;
import in.simplifymoney.ledgersync.store.DocumentStore;
import in.simplifymoney.ledgersync.store.DocumentStoreBenchmark;
import in.simplifymoney.ledgersync.store.DynamoDbDocumentStore;
import in.simplifymoney.ledgersync.store.InMemoryDocumentStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Command line entry point.
 *
 *   migrate                              apply db/migration/*.sql
 *   ingest  <corpus.jsonl>               read a corpus into the ledger (idempotent)
 *   report  <out-dir> [--include-legacy] write ledger.json, summary.json, reconciliation.json
 *   backfill [--in-memory|--dynamodb]    backfill SQL rows into the document store
 *   check-consistency [--in-memory|--dynamodb] verify SQL and document store agree
 *   benchmark [count]                    measure examined vs returned at 100,000 txns
 */
public final class App {

    private static final Path DB = Path.of("data", "ledger");
    private static final Path MIGRATIONS = Path.of("db", "migration");

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("usage: migrate | ingest <corpus.jsonl> | report <out-dir> [--include-legacy]"
                    + " | backfill [--in-memory|--dynamodb]"
                    + " | check-consistency [--in-memory|--dynamodb]"
                    + " | benchmark [count]");
            System.exit(2);
        }
        Files.createDirectories(DB.getParent());

        switch (args[0]) {
            case "migrate" -> {
                try (SqlLedgerStore store = new SqlLedgerStore(DB)) {
                    store.migrate(MIGRATIONS);
                    System.out.println("ledger rows: " + store.count()
                            + " (legacy=" + store.countByOrigin("legacy")
                            + ", ingest=" + store.countByOrigin("ingest") + ")");
                }
            }
            case "ingest" -> {
                if (args.length < 2) throw new IllegalArgumentException("ingest needs a corpus");
                try (SqlLedgerStore store = new SqlLedgerStore(DB)) {
                    store.migrate(MIGRATIONS);
                    var stats = new IngestService(new Parsers(), store)
                            .ingestFile(Path.of(args[1]));
                    System.out.println(stats);
                    System.out.println("ledger rows: " + store.count()
                            + " (legacy=" + store.countByOrigin("legacy")
                            + ", ingest=" + store.countByOrigin("ingest") + ")");
                }
            }
            case "report" -> {
                if (args.length < 2) throw new IllegalArgumentException("report needs a directory");
                boolean includeLegacy = args.length >= 3 && "--include-legacy".equals(args[2]);
                Path out = Path.of(args[1]);
                Files.createDirectories(out);
                try (SqlLedgerStore store = new SqlLedgerStore(DB)) {
                    store.migrate(MIGRATIONS);
                    List<LedgerRecord> ingestedRecords = store.allIngestedRecords();
                    List<NormalizedTxn> ledger;
                    List<LedgerRecord> reconRecords;
                    if (!includeLegacy && !ingestedRecords.isEmpty()) {
                        reconRecords = ingestedRecords;
                        ledger = ingestedRecords.stream().map(LedgerRecord::txn).toList();
                    } else {
                        ledger = store.all();
                        reconRecords = ledger.stream().map(LedgerRecord::withoutBalance).toList();
                    }
                    Files.writeString(out.resolve("ledger.json"),
                            Json.writePretty(Reports.ledgerDocument(ledger)));
                    Files.writeString(out.resolve("summary.json"),
                            Json.writePretty(Reports.summary(ledger)));
                    Files.writeString(out.resolve("reconciliation.json"),
                            Json.writePretty(Reports.reconciliationFromRecords(reconRecords)));
                    System.out.println("wrote 3 files to " + out + " (" + ledger.size() + " transactions)");
                }
            }
            case "backfill" -> {
                boolean inMemory = args.length >= 2 && "--in-memory".equals(args[1]);
                try (SqlLedgerStore store = new SqlLedgerStore(DB)) {
                    store.migrate(MIGRATIONS);
                    DocumentStore docStore = openDocumentStore(inMemory);
                    Backfill.Result result = new Backfill(store, docStore).run();
                    System.out.println("backfill complete: " + result);
                }
            }
            case "check-consistency" -> {
                boolean inMemory = args.length >= 2 && "--in-memory".equals(args[1]);
                try (SqlLedgerStore store = new SqlLedgerStore(DB)) {
                    store.migrate(MIGRATIONS);
                    DocumentStore docStore = openDocumentStore(inMemory);
                    if (inMemory) {
                        // In-memory mode has no prior process state; backfill first to demonstrate.
                        new Backfill(store, docStore).run();
                    }
                    List<ConsistencyChecker.Divergence> divergences =
                            new ConsistencyChecker(store, docStore).check();
                    System.out.println("divergences: " + divergences.size());
                    for (ConsistencyChecker.Divergence d : divergences) {
                        System.out.println("  " + d.what() + " | sql=" + d.inSql() + " | doc=" + d.inDocuments());
                    }
                    if (!divergences.isEmpty()) {
                        System.exit(1);
                    }
                }
            }
            case "benchmark" -> {
                String[] benchArgs = args.length >= 2 ? new String[]{args[1]} : new String[0];
                DocumentStoreBenchmark.main(benchArgs);
            }
            default -> {
                System.err.println("unknown command: " + args[0]);
                System.exit(2);
            }
        }
    }

    private static DocumentStore openDocumentStore(boolean inMemory) {
        if (inMemory) return new InMemoryDocumentStore();
        DynamoDbDocumentStore ddb = new DynamoDbDocumentStore();
        ddb.ensureTableExists();
        return ddb;
    }
}
