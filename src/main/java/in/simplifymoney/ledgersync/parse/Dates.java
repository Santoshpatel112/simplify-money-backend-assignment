package in.simplifymoney.ledgersync.parse;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;

/**
 * Bank SMS carry a local date and time and no timezone. The customer, the bank
 * and the branch are all in India, so these are IST.
 *
 * Bank alert emails carry RFC-2822 headers whose offset may be UTC (+0000) or
 * IST (+0530); those are normalized to IST while preserving the exact instant.
 */
public final class Dates {

    private Dates() {}

    public static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);

    private static final List<DateTimeFormatter> SMS_FORMATS = List.of(
            ci("dd-MM-yy HH:mm"),
            ci("dd/MM/yyyy HH:mm"),
            ci("dd MMM yy HH:mm"),
            ci("dd-MMM-yyyy HH:mm"),
            ci("dd MMM yyyy HH:mm"),
            ci("dd-MM-yyyy HH:mm"),
            ci("dd/MM/yy HH:mm"));

    private static final DateTimeFormatter EMAIL_RFC2822 = DateTimeFormatter.RFC_1123_DATE_TIME;

    private static DateTimeFormatter ci(String pattern) {
        return new DateTimeFormatterBuilder()
                .parseCaseInsensitive()
                .appendPattern(pattern)
                .toFormatter(Locale.ENGLISH);
    }

    /** Parse a local date-time written by a bank, as IST. */
    public static OffsetDateTime ist(String dateAndTime) {
        if (dateAndTime == null || dateAndTime.isBlank()) return null;
        String trimmed = dateAndTime.trim();
        for (DateTimeFormatter f : SMS_FORMATS) {
            try {
                return LocalDateTime.parse(trimmed, f).atOffset(IST);
            } catch (DateTimeParseException ignored) {
                // try the next shape
            }
        }
        return null;
    }

    /** Parse an RFC-2822 email Date header and convert the instant to IST. */
    public static OffsetDateTime emailIst(String rfc2822Date) {
        if (rfc2822Date == null || rfc2822Date.isBlank()) return null;
        try {
            return OffsetDateTime.parse(rfc2822Date.trim(), EMAIL_RFC2822)
                    .withOffsetSameInstant(IST);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    /** Format an OffsetDateTime in IST with explicit seconds (matches README schema). */
    public static String formatIso(OffsetDateTime dt) {
        return dt.withOffsetSameInstant(IST).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }
}
