package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.store.SingleTableDocumentModel.QueryMetrics;
import java.util.List;
import java.util.Set;

/**
 * Optional extension implemented by our concrete document stores so
 * ConsistencyChecker can also detect phantom accounts/rows and benchmarks
 * can read examined-vs-returned query metrics.
 */
public interface InspectableDocumentStore extends DocumentStore {

    /** All transaction items currently stored across all accounts and months. */
    List<NormalizedTxn> allTransactions();

    /** All account_last4 values that have any transaction or totals document. */
    Set<String> knownAccounts();

    /** Examined vs returned item counts from the most recent query. */
    QueryMetrics lastMetrics();
}
