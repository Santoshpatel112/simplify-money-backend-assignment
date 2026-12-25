package in.simplifymoney.ledgersync.ingest;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.parse.ParsedTxn.BalanceKind;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Assigns exactly one Category to each deduplicated transaction:
 *  1. TRANSFER: opposite-direction legs of identical amount on two different
 *     accounts within 15 minutes (1:1 greedy nearest-time matching).
 *  2. MICRO: remaining UPI debit of Rs.100.00 or less.
 *  3. SPEND: remaining debits.
 *  4. INCOME: remaining credits.
 */
public final class TransactionCategorizer {

    public static final BigDecimal MICRO_THRESHOLD = new BigDecimal("100.00");
    public static final Duration TRANSFER_WINDOW = Duration.ofMinutes(15);

    private static final Pattern UPI_MARKER = Pattern.compile("\\bUPI\\b", Pattern.CASE_INSENSITIVE);

    private TransactionCategorizer() {}

    /** Input candidate prior to category assignment. */
    public record Candidate(
            String accountLast4,
            OffsetDateTime occurredAt,
            Direction direction,
            BigDecimal amount,
            String merchant,
            List<String> sourceMessageIds,
            BigDecimal statedBalance,
            BalanceKind balanceKind) {}

    public static List<LedgerRecord> categorize(List<Candidate> candidates) {
        List<Candidate> sorted = new ArrayList<>(candidates);
        sorted.sort(Comparator
                .comparing((Candidate c) -> c.occurredAt().withOffsetSameInstant(Dates.IST))
                .thenComparing(Candidate::accountLast4)
                .thenComparing(Candidate::direction)
                .thenComparing(Candidate::amount)
                .thenComparing(c -> c.sourceMessageIds().isEmpty() ? "" : c.sourceMessageIds().get(0)));

        Set<Integer> transferIndices = findTransferLegs(sorted);

        List<LedgerRecord> out = new ArrayList<>(sorted.size());
        for (int i = 0; i < sorted.size(); i++) {
            Candidate c = sorted.get(i);
            Category category;
            if (transferIndices.contains(i)) {
                category = Category.TRANSFER;
            } else if (c.direction() == Direction.CREDIT) {
                category = Category.INCOME;
            } else if (isMicroUpiSpend(c.amount(), c.merchant())) {
                category = Category.MICRO;
            } else {
                category = Category.SPEND;
            }

            NormalizedTxn txn = new NormalizedTxn(
                    c.accountLast4(),
                    c.occurredAt().withOffsetSameInstant(Dates.IST),
                    c.direction(),
                    c.amount(),
                    category,
                    c.merchant(),
                    c.sourceMessageIds());
            out.add(new LedgerRecord(txn, c.statedBalance(), c.balanceKind()));
        }
        return out;
    }

    private static Set<Integer> findTransferLegs(List<Candidate> sorted) {
        record Pair(int debitIdx, int creditIdx, long deltaSeconds) {}

        List<Pair> pairs = new ArrayList<>();
        long maxSeconds = TRANSFER_WINDOW.toSeconds();

        for (int i = 0; i < sorted.size(); i++) {
            Candidate d = sorted.get(i);
            if (d.direction() != Direction.DEBIT) continue;
            // Credit card spends cannot be an outgoing leg of an own-account transfer.
            if (d.balanceKind() == BalanceKind.CREDIT_LIMIT) continue;

            for (int j = 0; j < sorted.size(); j++) {
                if (i == j) continue;
                Candidate c = sorted.get(j);
                if (c.direction() != Direction.CREDIT) continue;
                if (c.balanceKind() == BalanceKind.CREDIT_LIMIT) continue;
                if (d.accountLast4().equals(c.accountLast4())) continue;
                if (d.amount().compareTo(c.amount()) != 0) continue;

                long delta = Math.abs(Duration.between(d.occurredAt(), c.occurredAt()).toSeconds());
                if (delta <= maxSeconds) {
                    pairs.add(new Pair(i, j, delta));
                }
            }
        }

        pairs.sort(Comparator
                .comparingLong(Pair::deltaSeconds)
                .thenComparingInt(Pair::debitIdx)
                .thenComparingInt(Pair::creditIdx));

        Set<Integer> matched = new HashSet<>();
        for (Pair p : pairs) {
            if (matched.contains(p.debitIdx()) || matched.contains(p.creditIdx())) continue;
            matched.add(p.debitIdx());
            matched.add(p.creditIdx());
        }
        return matched;
    }

    public static boolean isMicroUpiSpend(BigDecimal amount, String merchant) {
        if (amount == null || amount.compareTo(MICRO_THRESHOLD) > 0) return false;
        if (merchant == null || merchant.isBlank()) return false;
        return UPI_MARKER.matcher(merchant).find();
    }
}
