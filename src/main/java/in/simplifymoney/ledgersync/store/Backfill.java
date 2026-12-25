package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.ingest.TxnKey;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Moves transactions from the legacy SQL store into the document store.
 *
 * Designed to be:
 *  - Deduplicating: SQL rows sharing the same natural key (account, IST timestamp,
 *    direction, amount) are canonicalized into one transaction with merged,
 *    sorted sourceMessageIds.
 *  - Idempotent & crash-safe: if interrupted partway and re-run, already-synced
 *    transactions are skipped without rewriting or inflating category totals.
 */
public final class Backfill {

    private final SqlLedgerStore source;
    private final DocumentStore target;

    public Backfill(SqlLedgerStore source, DocumentStore target) {
        this.source = source;
        this.target = target;
    }

    public Result run() {
        List<NormalizedTxn> sqlRows = source.all();
        Map<String, NormalizedTxn> canonical = canonicalize(sqlRows);

        long written = 0;
        long skipped = sqlRows.size() - canonical.size(); // duplicates collapsed from SQL

        for (NormalizedTxn txn : canonical.values()) {
            if (alreadySyncedIdentically(txn)) {
                skipped++;
                continue;
            }
            target.save(txn);
            written++;
        }

        return new Result(sqlRows.size(), written, skipped);
    }

    /**
     * Deduplicates SQL rows by canonical natural key, merging sourceMessageIds
     * (sorted, unique) and preferring non-blank merchant descriptions.
     */
    static Map<String, NormalizedTxn> canonicalize(List<NormalizedTxn> rows) {
        Map<String, NormalizedTxn> merged = new LinkedHashMap<>();
        for (NormalizedTxn row : rows) {
            OffsetDateTime ist = row.occurredAt().withOffsetSameInstant(Dates.IST);
            String key = TxnKey.of(row.accountLast4(), ist, row.direction(), row.amount());
            NormalizedTxn existing = merged.get(key);
            if (existing == null) {
                List<String> sortedIds = row.sourceMessageIds().stream().distinct().sorted().toList();
                merged.put(key, new NormalizedTxn(
                        row.accountLast4(), ist, row.direction(), row.amount(),
                        row.category(), row.merchant().trim(), sortedIds));
            } else {
                TreeSet<String> ids = new TreeSet<>(existing.sourceMessageIds());
                ids.addAll(row.sourceMessageIds());
                String merchant = !existing.merchant().isBlank() ? existing.merchant() : row.merchant().trim();
                merged.put(key, new NormalizedTxn(
                        existing.accountLast4(), ist, existing.direction(), existing.amount(),
                        existing.category(), merchant, new ArrayList<>(ids)));
            }
        }
        return merged;
    }

    private boolean alreadySyncedIdentically(NormalizedTxn expected) {
        for (String msgId : expected.sourceMessageIds()) {
            Optional<NormalizedTxn> foundOpt = target.byMessageId(msgId);
            if (foundOpt.isEmpty()) return false;
            if (!sameTransaction(expected, foundOpt.get())) return false;
        }
        return true;
    }

    private static boolean sameTransaction(NormalizedTxn a, NormalizedTxn b) {
        return a.accountLast4().equals(b.accountLast4())
                && a.occurredAt().withOffsetSameInstant(Dates.IST)
                        .equals(b.occurredAt().withOffsetSameInstant(Dates.IST))
                && a.direction() == b.direction()
                && a.amount().compareTo(b.amount()) == 0
                && a.category() == b.category()
                && a.merchant().equals(b.merchant())
                && a.sourceMessageIds().stream().distinct().sorted().toList()
                        .equals(b.sourceMessageIds().stream().distinct().sorted().toList());
    }

    public record Result(long read, long written, long skipped) {}
}
