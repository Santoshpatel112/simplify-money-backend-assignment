package in.simplifymoney.ledgersync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.parse.ParsedTxn;
import in.simplifymoney.ledgersync.parse.ParsedTxn.BalanceKind;
import in.simplifymoney.ledgersync.parse.Parsers;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ParsersTest {

    private final Parsers parsers = new Parsers();

    private static RawMessage sms(String id, String sender, String body) {
        return new RawMessage(id, "sms", sender,
                OffsetDateTime.parse("2026-07-04T12:00:00+05:30"), "dev-1", body);
    }

    private static RawMessage email(String id, String sender, String body) {
        return new RawMessage(id, "email", sender,
                OffsetDateTime.parse("2026-07-19T01:00:00+05:30"), "dev-1", body);
    }

    @Test
    void parsesHdfcV1WholeRupeeWithoutMatchingBalance() {
        Optional<ParsedTxn> out = parsers.parse(sms("m-1", "AD-HDFCBK-S",
                "Rs.5 debited from a/c **4821 on 04-07-26 at 11:54 to UPI/WATER CAN. Avl Bal: Rs.92,213.10. Not you? Call 18002586161"));
        assertTrue(out.isPresent());
        ParsedTxn t = out.get();
        assertEquals("4821", t.accountLast4());
        assertEquals(Direction.DEBIT, t.direction());
        assertEquals(new BigDecimal("5.00"), t.amount());
        assertEquals(new BigDecimal("92213.10"), t.statedBalance());
        assertEquals(BalanceKind.ACCOUNT_BALANCE, t.balanceKind());
        assertEquals(OffsetDateTime.parse("2026-07-04T11:54:00+05:30"), t.occurredAt());
    }

    @Test
    void parsesHdfcV2MultilineWholeRupeeNoSpace() {
        Optional<ParsedTxn> out = parsers.parse(sms("m-2", "AD-HDFCBK-S",
                "Sent INR20\nTo: UPI/CHAIWALA\nOn: 01 Aug 26 20:06\nA/c: XX4821\nAvailable Balance: INR 53748.76\n-HDFC Bank"));
        assertTrue(out.isPresent());
        assertEquals(new BigDecimal("20.00"), out.get().amount());
        assertEquals("UPI/CHAIWALA", out.get().merchant());
        assertEquals(Direction.DEBIT, out.get().direction());
    }

    @Test
    void parsesHdfcCardAsCreditLimitNotAccountBalance() {
        Optional<ParsedTxn> out = parsers.parse(sms("m-3", "AD-HDFCBK-S",
                "Rs.1,249.99 spent on HDFC Bank Card x3310 at BLINKIT on 03-07-26 11:51. Avl Limit: Rs.1,96,250.03"));
        assertTrue(out.isPresent());
        assertEquals("3310", out.get().accountLast4());
        assertEquals(new BigDecimal("1249.99"), out.get().amount());
        assertEquals(BalanceKind.CREDIT_LIMIT, out.get().balanceKind());
    }

    @Test
    void parsesSettledEMandateWithBalanceAndSkipsReminderWithoutBalance() {
        Optional<ParsedTxn> settled = parsers.parse(sms("m-4", "AD-HDFCBK-S",
                "E-mandate! Rs.649.00 will be deducted from your HDFC Bank A/c XX4821 on 22-07-26 at 06:15 for NETFLIX ENTERTAINMENT. Avl Bal: Rs.46,868.04"));
        assertTrue(settled.isPresent());
        assertEquals(new BigDecimal("649.00"), settled.get().amount());

        Optional<ParsedTxn> reminder = parsers.parse(sms("m-5", "AD-HDFCBK-S",
                "E-mandate! Rs.649.00 will be deducted from your HDFC Bank A/c XX4821 on 22-08-26 at 06:15 for NETFLIX ENTERTAINMENT."));
        assertTrue(reminder.isEmpty());
    }

    @Test
    void parsesIciciV1AndV2IncludingWholeRupees() {
        Optional<ParsedTxn> v1 = parsers.parse(sms("m-6", "VM-ICICIB-T",
                "Dear Customer, Acct XX9075 is credited with INR 18,000 on 01/07/2026 21:14. Info: NEFT INWARD SELF. Avl Bal Rs.49,882.25 -ICICI Bank"));
        assertTrue(v1.isPresent());
        assertEquals(new BigDecimal("18000.00"), v1.get().amount());
        assertEquals(Direction.CREDIT, v1.get().direction());

        Optional<ParsedTxn> v2 = parsers.parse(sms("m-7", "VM-ICICIB-T",
                "ICICI Bank Acct XX9075 Dr INR 25 on 05-Aug-2026 07:51; UPI/VEGETABLE VENDOR ref no 216695933242. BalAvl Rs 63,239.45"));
        assertTrue(v2.isPresent());
        assertEquals(new BigDecimal("25.00"), v2.get().amount());
        assertEquals("UPI/VEGETABLE VENDOR", v2.get().merchant());
        assertEquals(new BigDecimal("63239.45"), v2.get().statedBalance());
        assertEquals(OffsetDateTime.parse("2026-08-05T07:51:00+05:30"), v2.get().occurredAt());
    }

    @Test
    void parsesEmailAndNormalizesUtcToIstAcrossMidnight() {
        String body = "Date: Sat, 18 Jul 2026 18:50:00 +0000\n"
                + "Subject: Transaction alert on your account\n\n"
                + "Dear Customer,\n\n"
                + "Your account ending 4821 has been debited with INR 412.67.\n"
                + "Merchant / Remarks: UBER INDIA\n"
                + "Transaction reference: 4190129089\n\n"
                + "This is a system generated email.";
        Optional<ParsedTxn> out = parsers.parse(email("m-8", "alerts@hdfcbank.net", body));
        assertTrue(out.isPresent());
        ParsedTxn t = out.get();
        assertEquals(Dates.IST, t.occurredAt().getOffset());
        assertEquals(OffsetDateTime.parse("2026-07-19T00:20:00+05:30"), t.occurredAt());
        assertEquals(new BigDecimal("412.67"), t.amount());
        assertEquals("UBER INDIA", t.merchant());
    }

    @Test
    void rejectsOtpPromoDeliveryBalanceEnquiryAndPhishing() {
        assertTrue(parsers.parse(sms("p-1", "AD-HDFCBK-S",
                "268880 is your OTP for txn of Rs.5160.00 on HDFC Bank Card. Valid for 5 min.")).isEmpty());
        assertTrue(parsers.parse(sms("p-2", "AD-HDFCBK-S",
                "Avl Bal in a/c **9075 is Rs.50,862.08 as on 11-07-26. Download HDFC Bank MobileBanking app.")).isEmpty());
        assertTrue(parsers.parse(sms("p-3", "VM-ICICIB-T",
                "Get a pre-approved Personal Loan of upto Rs.5,00,000 at 10.5% p.a. Click to know more.")).isEmpty());
        assertTrue(parsers.parse(sms("p-4", "VK-ICICIB",
                "Dear Customer your ICICI netbanking will be suspended today. Verify PAN immediately at icicibank-secure.co/152459 to avoid debit of Rs.5126.00")).isEmpty());
        assertTrue(parsers.parse(sms("p-5", "BP-DELHVY",
                "Your order is out for delivery and will arrive by 7 PM. Track: dlhvry.in/9856586")).isEmpty());
        assertTrue(parsers.parse(sms("p-6", "AX-SWGGYX",
                "Your Swiggy order is on the way! Rahul is 5 mins away.")).isEmpty());
        assertTrue(parsers.parse(null).isEmpty());
    }

    private static final String HDFC_DEBIT =
            "Rs.499.00 debited from a/c **4821 on 04-07-26 at 11:54 to SWIGGY. Avl Bal: Rs.12,000.10. Not you? Call 18002586161";

    @Test
    void acceptsAnyOperatorPrefixButOnlyTransactionalOrServiceSuffix() {
        // Same bank, different operator/circle prefix: still the bank.
        assertTrue(parsers.parse(sms("s-1", "VM-HDFCBK-T", HDFC_DEBIT)).isPresent());
        assertTrue(parsers.parse(sms("s-2", "JD-HDFCBK-S", HDFC_DEBIT)).isPresent());
        // Promotional suffix, missing suffix, or a look-alike entity: not the bank.
        assertTrue(parsers.parse(sms("s-3", "AD-HDFCBK-P", HDFC_DEBIT)).isEmpty());
        assertTrue(parsers.parse(sms("s-4", "VK-HDFCBK", HDFC_DEBIT)).isEmpty());
        assertTrue(parsers.parse(sms("s-5", "AD-HDFCBN-S", HDFC_DEBIT)).isEmpty());
        assertTrue(parsers.parse(sms("s-6", "+919812345678", HDFC_DEBIT)).isEmpty());
    }

    @Test
    void rejectsHostileMessagesThatQuoteAPerfectTemplate() {
        // Template quoted after a lure, from the real header: not anchored at the start -> rejected.
        assertTrue(parsers.parse(sms("h-1", "AD-HDFCBK-S",
                "ALERT: " + HDFC_DEBIT)).isEmpty());
        // Real template, but with a link to a look-alike domain appended.
        assertTrue(parsers.parse(sms("h-2", "AD-HDFCBK-S",
                HDFC_DEBIT + " Dispute at hdfc-secure.co/r/8812")).isEmpty());
        assertTrue(parsers.parse(sms("h-3", "VM-ICICIB-T",
                "ICICI Bank Acct XX9075 Cr INR 50,000.00 on 05-Aug-2026 07:51; REFUND ref no 216695933242. "
                        + "BalAvl Rs 63,239.45 Claim: https://icici-refunds.in/x")).isEmpty());
        // Perfect alert email, wrong domain.
        String body = "Date: Wed, 29 Jul 2026 21:22:00 +0530\n"
                + "Subject: Transaction alert on your account\n\n"
                + "Dear Customer,\n\n"
                + "Your account ending 4821 has been credited with INR 25,000.00.\n"
                + "Merchant / Remarks: REFUND\n"
                + "Transaction reference: 8918827675\n";
        assertTrue(parsers.parse(email("h-4", "alerts@hdfcbank-alerts.com", body)).isEmpty());
        assertTrue(parsers.parse(email("h-5", "alerts@hdfcbank.net.evil.io", body)).isEmpty());
        assertTrue(parsers.parse(email("h-6", "HDFC Bank <alerts@hdfcbank.net>", body)).isPresent());
    }

    @Test
    void merchantNamesThatLookLikeLureWordsAreNotHostile() {
        // "PAN SHOP", "BLINKIT" (contains 'link'), "UPI MANDATE VERIFY" are real merchants in corpus-a.
        // A keyword blocklist would have dropped them; the link/anchor rules do not.
        assertTrue(parsers.parse(sms("k-1", "AD-HDFCBK-S",
                "Rs 90 debited from a/c **4821 on 16-07-26 at 14:09 to UPI/PAN SHOP. Avl Bal: Rs.72,773.77. Not you? Call 18002586161")).isPresent());
        assertTrue(parsers.parse(sms("k-2", "VM-ICICIB-T",
                "ICICI Bank Acct XX9075 Dr INR 0.50 on 26-Jul-2026 10:05; UPI MANDATE VERIFY ref no 349951753536. BalAvl Rs 52,005.13")).isPresent());
        assertTrue(parsers.parse(sms("k-3", "AD-HDFCBK-S",
                "Rs 1,249.99 spent on HDFC Bank Card x3310 at BLINKIT on 03-07-26 11:51. Avl Limit: Rs.196,250.03. Not you? Call 18002586161")).isPresent());
    }
}
