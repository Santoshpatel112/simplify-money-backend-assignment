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
 * ICICI Bank SMS.
 *
 * Handles both formats in production:
 *  - V1: "Dear Customer, Acct XX9075 is debited with INR 22.50 on 01/07/2026 10:22. Info: ..."
 *  - V2: "ICICI Bank Acct XX9075 Dr INR 10.00 on 23-Jul-2026 21:41; UPI/MILK BOOTH ref no ... BalAvl Rs ..."
 */
public final class IciciSmsParser implements MessageParser {

    public static final String SENDER = "VM-ICICIB-T";
    /** DLT entity id; the operator prefix varies per delivery and is not checked. */
    public static final String ENTITY = "ICICIB";

    private static final String AMT = "(?:Rs\\.?|INR)\\s*(?<amt>[0-9,]+(?:\\.[0-9]{1,2})?)(?![0-9]|\\.[0-9])";

    private static final Pattern V1 = Pattern.compile(
            "^\\s*(?:Dear Customer,\\s*)?Acct XX(?<acct>\\d{4}) is (?<dir>debited|credited) with " + AMT + " "
                    + "on (?<when>\\d{2}/\\d{2}/\\d{4} \\d{2}:\\d{2})\\. "
                    + "Info: (?<merchant>[^.]+)\\.",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern V2 = Pattern.compile(
            "^\\s*ICICI Bank Acct XX(?<acct>\\d{4}) (?<dir>Dr|Cr) " + AMT + " "
                    + "on (?<when>\\d{2}-[A-Za-z]{3}-\\d{4} \\d{2}:\\d{2});\\s*"
                    + "(?<merchant>.+?)\\s+ref\\s+no\\s+[A-Za-z0-9]+",
            Pattern.CASE_INSENSITIVE);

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
            Direction d = "debited".equalsIgnoreCase(v1.group("dir"))
                    ? Direction.DEBIT : Direction.CREDIT;
            return build(m, v1.group("acct"), v1.group("when"), d, v1.group("amt"), v1.group("merchant"));
        }

        Matcher v2 = V2.matcher(body);
        if (v2.find()) {
            Direction d = "Dr".equalsIgnoreCase(v2.group("dir"))
                    ? Direction.DEBIT : Direction.CREDIT;
            return build(m, v2.group("acct"), v2.group("when"), d, v2.group("amt"), v2.group("merchant"));
        }

        return Optional.empty();
    }

    private Optional<ParsedTxn> build(RawMessage m, String acct, String when,
                                      Direction dir, String rawAmount, String merchant) {
        BigDecimal amount = Amounts.parseRaw(rawAmount);
        OffsetDateTime at = Dates.ist(when);
        if (amount == null || amount.signum() <= 0 || at == null) return Optional.empty();

        BigDecimal balance = Amounts.statedBalance(m.body());
        BalanceKind kind = balance == null ? BalanceKind.NONE : BalanceKind.ACCOUNT_BALANCE;
        return Optional.of(new ParsedTxn(acct, at, dir, amount, merchant.trim(),
                balance, m.messageId(), kind));
    }
}
