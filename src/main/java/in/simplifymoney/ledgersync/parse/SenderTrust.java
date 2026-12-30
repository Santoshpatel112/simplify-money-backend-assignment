package in.simplifymoney.ledgersync.parse;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides whether a message could have come from a bank at all, before any
 * template matching happens.
 *
 * Why this exists: the corpus contains phishing that quotes rupee amounts
 * ("...to avoid debit of Rs.5126.00") from a look-alike header (VK-ICICIB, no
 * DLT suffix) with a look-alike domain (icicibank-secure.co). Matching on the
 * exact header string "AD-HDFCBK-S" would have caught it too, but would also
 * drop every real alert the moment the operator prefix changes (VM-, JD-, AX-
 * are all legitimate prefixes for the same bank). So we trust the entity part
 * of the header plus a transactional/service suffix, and nothing else.
 */
public final class SenderTrust {

    private SenderTrust() {}

    /** TRAI DLT header: 2-letter operator/circle prefix, 6-char entity id, -S (service) or -T (transactional). */
    private static final Pattern DLT_HEADER = Pattern.compile("^[A-Z]{2}-([A-Z0-9]{6})-([A-Z])$");

    /** Domains our banks actually send from. Anything else is untrusted, however official it looks. */
    private static final Set<String> BANK_DOMAINS = Set.of("hdfcbank.net", "hdfcbank.com", "icicibank.com");

    private static final Pattern EMAIL_ADDRESS = Pattern.compile("([A-Za-z0-9._%+-]+)@([A-Za-z0-9.-]+)");

    /** A URL or bare domain-with-path. Real alerts in the corpus never carry one; phishing always does. */
    private static final Pattern LINK = Pattern.compile(
            "(?i)\\bhttps?://([a-z0-9.-]+)|\\bwww\\.([a-z0-9.-]+)|\\b([a-z0-9-]+(?:\\.[a-z0-9-]+)+)/");

    public static boolean isBankSms(String sender, String entity) {
        if (sender == null) return false;
        Matcher m = DLT_HEADER.matcher(sender.trim().toUpperCase(Locale.ROOT));
        if (!m.matches()) return false;
        String suffix = m.group(2);
        return m.group(1).equals(entity) && (suffix.equals("S") || suffix.equals("T"));
    }

    public static boolean isBankEmail(String sender) {
        if (sender == null) return false;
        Matcher m = EMAIL_ADDRESS.matcher(sender);
        String domain = null;
        while (m.find()) domain = m.group(2).toLowerCase(Locale.ROOT); // last address wins ("Name <a@b>")
        if (domain == null) return false;
        for (String bank : BANK_DOMAINS) {
            if (domain.equals(bank) || domain.endsWith("." + bank)) return true;
        }
        return false;
    }

    /** True when the body links anywhere other than a bank's own domain. */
    public static boolean containsForeignLink(String body) {
        if (body == null) return false;
        Matcher m = LINK.matcher(body);
        while (m.find()) {
            String host = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
            if (host == null) return true;
            host = host.toLowerCase(Locale.ROOT);
            boolean bank = false;
            for (String d : BANK_DOMAINS) {
                if (host.equals(d) || host.endsWith("." + d)) { bank = true; break; }
            }
            if (!bank) return true;
        }
        return false;
    }
}
