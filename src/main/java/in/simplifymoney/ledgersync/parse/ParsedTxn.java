package in.simplifymoney.ledgersync.parse;

import in.simplifymoney.ledgersync.model.Direction;
import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * What a single message says, before anything has been decided about it.
 *
 * statedBalance is the account balance or credit limit the bank quoted in the
 * message, when it quoted one. It may be null.
 */
public record ParsedTxn(
        String accountLast4,
        OffsetDateTime occurredAt,
        Direction direction,
        BigDecimal amount,
        String merchant,
        BigDecimal statedBalance,
        String sourceMessageId,
        BalanceKind balanceKind) {

    /** Distinguishes savings running balances from credit card available limits. */
    public enum BalanceKind {
        NONE,
        ACCOUNT_BALANCE,
        CREDIT_LIMIT
    }

    /** Backward-compatible constructor inferring balance kind from statedBalance. */
    public ParsedTxn(
            String accountLast4,
            OffsetDateTime occurredAt,
            Direction direction,
            BigDecimal amount,
            String merchant,
            BigDecimal statedBalance,
            String sourceMessageId) {
        this(accountLast4, occurredAt, direction, amount, merchant, statedBalance,
                sourceMessageId, statedBalance == null ? BalanceKind.NONE : BalanceKind.ACCOUNT_BALANCE);
    }

    public ParsedTxn {
        balanceKind = balanceKind == null ? BalanceKind.NONE : balanceKind;
    }
}
