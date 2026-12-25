package in.simplifymoney.ledgersync.parse;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rupee amounts as banks write them.
 *
 * Handles the prefixes we see in practice - "Rs.", "Rs ", "INR ", "INR" - both
 * whole-rupee amounts ("Rs.5", "INR 18,000") and decimal amounts ("Rs.2,499.50"),
 * and strips thousands separators before handing back a BigDecimal with scale 2.
 */
public final class Amounts {

    private Amounts() {}

    /**
     * Matches rupee amounts with optional 1-2 decimal digits.
     * Negative lookahead forbids matching a truncated prefix of a >2-decimal value.
     */
    private static final Pattern AMOUNT = Pattern.compile(
            "(?:Rs\\.?|INR)\\s*([0-9,]+(?:\\.[0-9]{1,2})?)(?![0-9]|\\.[0-9])",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern BALANCE = Pattern.compile(
            "(?:Avl\\s*Bal|Available\\s*Balance|BalAvl|Avl\\s*Limit)\\s*:?\\s*"
                    + "(?:Rs\\.?|INR)\\s*([0-9,]+(?:\\.[0-9]{1,2})?)(?![0-9]|\\.[0-9])",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern BALANCE_CLAUSE = Pattern.compile(
            "(?:Avl\\s*Bal|Available\\s*Balance|BalAvl|Avl\\s*Limit)\\b.*",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * The transaction amount: the first rupee figure in the message BEFORE any
     * trailing balance/limit clause, so a balance can never masquerade as a spend.
     */
    public static BigDecimal first(String body) {
        if (body == null || body.isBlank()) return null;
        String withoutBalance = BALANCE_CLAUSE.matcher(body).replaceAll("");
        Matcher m = AMOUNT.matcher(withoutBalance);
        if (!m.find()) return null;
        return parseRaw(m.group(1));
    }

    /** The balance or credit limit the bank quoted, if it quoted one. */
    public static BigDecimal statedBalance(String body) {
        if (body == null || body.isBlank()) return null;
        Matcher m = BALANCE.matcher(body);
        if (!m.find()) return null;
        return parseRaw(m.group(1));
    }

    /** Parse a captured numeric string (e.g. "18,000" or "2,499.5") to scale-2 BigDecimal. */
    public static BigDecimal parseRaw(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.replace(",", "").trim();
        if (clean.isEmpty()) return null;
        BigDecimal value = new BigDecimal(clean);
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }
}
