package in.simplifymoney.ledgersync.parse;

import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.parse.ParsedTxn.BalanceKind;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HDFC Bank SMS.
 *
 * Handles:
 *  - V1 single-line savings debit/credit ("Rs.5 debited from a/c **4821 ...")
 *  - V2 multi-line savings debit/credit ("Sent INR20.00\nTo: ...")
 *  - Credit card spend ("Rs.1,249.99 spent on HDFC Bank Card x3310 ... Avl Limit: ...")
 *  - Settled e-mandate confirmation ("E-mandate! Rs.649.00 will be deducted ... Avl Bal: ...")
 *    only when a post-debit balance is stated so future reminders are excluded.
 */
public final class HdfcSmsParser implements MessageParser {

    public static final String SENDER = "AD-HDFCBK-S";
    /** DLT entity id; the operator prefix (AD-, VM-, JD-...) varies per delivery and is not checked. */
    public static final String ENTITY = "HDFCBK";

    private static final String AMT = "(?:Rs\\.?|INR)\\s*(?<amt>[0-9,]+(?:\\.[0-9]{1,2})?)(?![0-9]|\\.[0-9])";

    // Templates are anchored to the start of the body: a real alert IS the template,
    // whereas a hostile message can only quote one somewhere in the middle.
    private static final Pattern V1 = Pattern.compile(
            "^\\s*" + AMT + "\\s+(?<dir>debited from|credited to) a/c (?:\\*\\*|XX)(?<acct>\\d{4}) "
                    + "on (?<when>\\d{2}-\\d{2}-\\d{2} (?:at )?\\d{2}:\\d{2}) "
                    + "(?:to|by) (?<merchant>[^.]+)\\.",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern V2 = Pattern.compile(
            "^(?<dir>Sent|Received)\\s+" + AMT + "\\s*\\n(?:To|From):\\s*(?<merchant>.+?)\\s*\\n"
                    + "On:\\s*(?<when>\\d{2} [A-Za-z]{3} \\d{2} \\d{2}:\\d{2})\\s*\\n"
                    + "A/c:\\s*XX(?<acct>\\d{4})",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern CARD = Pattern.compile(
            "^\\s*" + AMT + "\\s+spent on HDFC Bank Card x(?<acct>\\d{4}) at (?<merchant>.+?) "
                    + "on (?<when>\\d{2}-\\d{2}-\\d{2} \\d{2}:\\d{2})\\.",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern E_MANDATE = Pattern.compile(
            "^E-mandate!\\s*" + AMT + "\\s+will be deducted from your HDFC Bank A/c "
                    + "(?:XX|\\*\\*)(?<acct>\\d{4}) on (?<when>\\d{2}-\\d{2}-\\d{2} (?:at )?\\d{2}:\\d{2}) "
                    + "for (?<merchant>[^.]+?)(?:\\.\\s*(?:Avl|Available)|$)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern AVL_LIMIT = Pattern.compile("Avl\\s*Limit", Pattern.CASE_INSENSITIVE);

    @Override
    public boolean supports(RawMessage m) {
        return m != null && "sms".equalsIgnoreCase(m.channel()) && SenderTrust.isBankSms(m.sender(), ENTITY);
    }

    @Override
    public Optional<ParsedTxn> parse(RawMessage m) {
        if (m == null || m.body() == null || m.body().isBlank()) return Optional.empty();
        if (SenderTrust.containsForeignLink(m.body())) return Optional.empty();
        String body = m.body();

        Matcher v1 = V1.matcher(body);
        if (v1.find()) {
            Direction d = v1.group("dir").toLowerCase().startsWith("debited")
                    ? Direction.DEBIT : Direction.CREDIT;
            return build(m, v1.group("acct"), v1.group("when").replace(" at ", " "),
                    d, v1.group("amt"), v1.group("merchant"), false);
        }

        Matcher v2 = V2.matcher(body);
        if (v2.find()) {
            Direction d = "Sent".equalsIgnoreCase(v2.group("dir"))
                    ? Direction.DEBIT : Direction.CREDIT;
            return build(m, v2.group("acct"), v2.group("when"),
                    d, v2.group("amt"), v2.group("merchant"), false);
        }

        Matcher card = CARD.matcher(body);
        if (card.find()) {
            return build(m, card.group("acct"), card.group("when"),
                    Direction.DEBIT, card.group("amt"), card.group("merchant"), true);
        }

        Matcher mandate = E_MANDATE.matcher(body);
        if (mandate.find()) {
            BigDecimal balance = Amounts.statedBalance(body);
            // Treat e-mandate SMS as a completed transaction only when a balance is quoted.
            if (balance == null) return Optional.empty();
            return build(m, mandate.group("acct"), mandate.group("when").replace(" at ", " "),
                    Direction.DEBIT, mandate.group("amt"), mandate.group("merchant"), false);
        }

        return Optional.empty();
    }

    private Optional<ParsedTxn> build(RawMessage m, String acct, String when,
                                      Direction dir, String rawAmount, String merchant,
                                      boolean isCard) {
        BigDecimal amount = Amounts.parseRaw(rawAmount);
        OffsetDateTime at = Dates.ist(when);
        if (amount == null || amount.signum() <= 0 || at == null) return Optional.empty();

        BigDecimal balance = Amounts.statedBalance(m.body());
        BalanceKind kind;
        if (balance == null) {
            kind = BalanceKind.NONE;
        } else if (isCard || AVL_LIMIT.matcher(m.body()).find()) {
            kind = BalanceKind.CREDIT_LIMIT;
        } else {
            kind = BalanceKind.ACCOUNT_BALANCE;
        }

        return Optional.of(new ParsedTxn(acct, at, dir, amount, merchant.trim(),
                balance, m.messageId(), kind));
    }
}
