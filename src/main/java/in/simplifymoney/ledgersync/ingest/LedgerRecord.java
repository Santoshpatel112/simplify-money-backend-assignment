package in.simplifymoney.ledgersync.ingest;

import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.ParsedTxn.BalanceKind;
import java.math.BigDecimal;
import java.util.Objects;

/**
 * Wraps the frozen NormalizedTxn contract with optional bank-stated balance
 * metadata used for balance-chain reconciliation.
 */
public record LedgerRecord(
        NormalizedTxn txn,
        BigDecimal statedBalance,
        BalanceKind balanceKind) {

    public LedgerRecord {
        Objects.requireNonNull(txn, "txn");
        balanceKind = balanceKind == null ? BalanceKind.NONE : balanceKind;
    }

    public static LedgerRecord withoutBalance(NormalizedTxn txn) {
        return new LedgerRecord(txn, null, BalanceKind.NONE);
    }
}
