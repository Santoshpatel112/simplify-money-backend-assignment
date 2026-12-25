package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.ingest.LedgerRecord;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Used by SelfCheck and by tests. Keeps everything it is given. */
public final class InMemoryLedgerStore implements LedgerStore {

    private final List<LedgerRecord> records = new ArrayList<>();

    @Override public void save(NormalizedTxn txn) { records.add(LedgerRecord.withoutBalance(txn)); }

    public void saveRecord(LedgerRecord record) { records.add(record); }

    public void replaceAllRecords(List<LedgerRecord> newRecords) {
        records.clear();
        records.addAll(newRecords);
    }

    public List<LedgerRecord> allRecords() { return Collections.unmodifiableList(records); }

    @Override public List<NormalizedTxn> all() {
        return records.stream().map(LedgerRecord::txn).toList();
    }

    @Override public long count() { return records.size(); }
}
