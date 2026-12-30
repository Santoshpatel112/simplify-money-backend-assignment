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
 * Bank transaction alert emails.
 *
 * Parses RFC-2822 Date headers (normalizing UTC or any other offset to IST)
 * and extracts account, direction, amount, and merchant strictly from
 * structured transaction alert templates.
 */
public final class EmailParser implements MessageParser {

    private static final Pattern ALERT = Pattern.compile(
            "(?s)Date:\\s*(?<date>[^\\r\\n]+)\\r?\\n"
                    + "Subject:\\s*(?<subject>[^\\r\\n]+)\\r?\\n.*?"
                    + "Your account ending (?<acct>\\d{4}) has been (?<dir>debited|credited) with "
                    + "(?:Rs\\.?|INR)\\s*(?<amt>[0-9,]+(?:\\.[0-9]{1,2})?)(?![0-9]|\\.[0-9])\\."
                    + "\\s*\\r?\\nMerchant\\s*/\\s*Remarks:\\s*(?<merchant>[^\\r\\n]+)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern NON_TXN_SUBJECT = Pattern.compile(
            "otp|one[- ]time|verify|suspended|pre-approved|offer|loan|promo|newsletter",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PHISHING_BODY = Pattern.compile(
            "verify\\s+pan|will\\s+be\\s+suspended|avoid\\s+debit|click\\s+here",
            Pattern.CASE_INSENSITIVE);

    @Override
    public boolean supports(RawMessage m) {
        // Only mail from a bank's own domain is evidence. A perfectly formatted alert from
        // alerts@hdfc-bank-secure.com is exactly what a phishing kit would send.
        return m != null && "email".equalsIgnoreCase(m.channel()) && SenderTrust.isBankEmail(m.sender());
    }

    @Override
    public Optional<ParsedTxn> parse(RawMessage m) {
        if (m == null || m.body() == null || m.body().isBlank()) return Optional.empty();
        if (PHISHING_BODY.matcher(m.body()).find()) return Optional.empty();
        if (SenderTrust.containsForeignLink(m.body())) return Optional.empty();
        Matcher match = ALERT.matcher(m.body());
        if (!match.find()) return Optional.empty();

        String subject = match.group("subject").trim();
        if (NON_TXN_SUBJECT.matcher(subject).find()) return Optional.empty();

        OffsetDateTime at = Dates.emailIst(match.group("date"));
        BigDecimal amount = Amounts.parseRaw(match.group("amt"));
        if (at == null || amount == null || amount.signum() <= 0) return Optional.empty();

        Direction dir = "debited".equalsIgnoreCase(match.group("dir"))
                ? Direction.DEBIT : Direction.CREDIT;
        String merchant = match.group("merchant").trim();
        BigDecimal balance = Amounts.statedBalance(m.body());
        BalanceKind kind = balance == null ? BalanceKind.NONE : BalanceKind.ACCOUNT_BALANCE;

        return Optional.of(new ParsedTxn(match.group("acct"), at, dir, amount,
                merchant, balance, m.messageId(), kind));
    }
}
