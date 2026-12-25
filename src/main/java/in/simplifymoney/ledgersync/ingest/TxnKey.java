package in.simplifymoney.ledgersync.ingest;

import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.parse.ParsedTxn;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;

/**
 * Canonical natural key identifying one real-world transaction across
 * duplicate uploads, SMS+email pairs, SQL rows, and document store items.
 */
public final class TxnKey {

    private TxnKey() {}

    public static String of(String accountLast4, OffsetDateTime occurredAt,
                            Direction direction, BigDecimal amount) {
        long epochSec = occurredAt.withOffsetSameInstant(Dates.IST).toEpochSecond();
        String normAmount = amount.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
        return accountLast4 + "|" + epochSec + "|" + direction.name() + "|" + normAmount;
    }

    public static String of(ParsedTxn p) {
        return of(p.accountLast4(), p.occurredAt(), p.direction(), p.amount());
    }

    public static String of(NormalizedTxn t) {
        return of(t.accountLast4(), t.occurredAt(), t.direction(), t.amount());
    }
}
