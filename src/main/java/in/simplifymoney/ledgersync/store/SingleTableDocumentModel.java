package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.ingest.TxnKey;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared key schema and serialization for the single-table DynamoDB design.
 *
 * Table: ledger_sync (PK: String, SK: String)
 *  - Transaction item: PK = ACCT#<last4>#MONTH#<YYYY-MM>, SK = TXN#<occurredAtIsoIST>#<txnKey>
 *  - Totals item:      PK = ACCT#<last4>#TOTALS,          SK = SUMMARY
 *  - Message lookup:   PK = MSG#<messageId>,              SK = TXN
 *
 * Zero GSIs required. Monetary amounts are stored as exact 2-decimal Strings.
 */
public final class SingleTableDocumentModel {

    public static final String ENTITY_TXN = "TXN";
    public static final String ENTITY_TOTALS = "TOTALS";
    public static final String ENTITY_MSG_REF = "MSG_REF";

    private SingleTableDocumentModel() {}

    public record QueryMetrics(long examined, long returned) {}

    public static String monthPk(String accountLast4, YearMonth month) {
        return "ACCT#" + accountLast4 + "#MONTH#" + month;
    }

    public static String txnSk(NormalizedTxn txn) {
        String iso = Dates.formatIso(txn.occurredAt());
        return "TXN#" + iso + "#" + TxnKey.of(txn);
    }

    public static String totalsPk(String accountLast4) {
        return "ACCT#" + accountLast4 + "#TOTALS";
    }

    public static String totalsSk() {
        return "SUMMARY";
    }

    public static String messagePk(String messageId) {
        return "MSG#" + messageId;
    }

    public static String messageSk() {
        return "TXN";
    }

    public static Map<Category, BigDecimal> emptyTotals() {
        Map<Category, BigDecimal> out = new EnumMap<>(Category.class);
        BigDecimal zero = BigDecimal.ZERO.setScale(2, RoundingMode.UNNECESSARY);
        for (Category c : Category.values()) {
            out.put(c, zero);
        }
        return out;
    }

    public static Map<String, Object> toTxnDocument(NormalizedTxn t) {
        List<String> sortedIds = t.sourceMessageIds().stream().distinct().sorted().toList();
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("PK", monthPk(t.accountLast4(), YearMonth.from(t.occurredAt().withOffsetSameInstant(Dates.IST))));
        doc.put("SK", txnSk(t));
        doc.put("entity_type", ENTITY_TXN);
        doc.put("txn_key", TxnKey.of(t));
        doc.put("account_last4", t.accountLast4());
        doc.put("occurred_at", Dates.formatIso(t.occurredAt()));
        doc.put("direction", t.direction().name());
        doc.put("amount", t.amount().setScale(2, RoundingMode.UNNECESSARY).toPlainString());
        doc.put("category", t.category().name());
        doc.put("merchant", t.merchant());
        doc.put("source_message_ids", sortedIds);
        return doc;
    }

    public static Map<String, Object> toMessageRefDocument(String messageId, NormalizedTxn t) {
        Map<String, Object> doc = toTxnDocument(t);
        String txnPk = (String) doc.get("PK");
        String txnSk = (String) doc.get("SK");
        doc.put("PK", messagePk(messageId));
        doc.put("SK", messageSk());
        doc.put("entity_type", ENTITY_MSG_REF);
        doc.put("message_id", messageId);
        doc.put("txn_pk", txnPk);
        doc.put("txn_sk", txnSk);
        return doc;
    }

    public static Map<String, Object> toTotalsDocument(String accountLast4, Map<Category, BigDecimal> totals) {
        Map<String, String> encoded = new LinkedHashMap<>();
        for (Category c : Category.values()) {
            BigDecimal v = totals.getOrDefault(c, BigDecimal.ZERO).setScale(2, RoundingMode.UNNECESSARY);
            encoded.put(c.name(), v.toPlainString());
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("PK", totalsPk(accountLast4));
        doc.put("SK", totalsSk());
        doc.put("entity_type", ENTITY_TOTALS);
        doc.put("account_last4", accountLast4);
        doc.put("totals", encoded);
        return doc;
    }

    @SuppressWarnings("unchecked")
    public static NormalizedTxn fromDocument(Map<String, Object> doc) {
        String acct = (String) doc.get("account_last4");
        OffsetDateTime occurredAt = OffsetDateTime.parse((String) doc.get("occurred_at"))
                .withOffsetSameInstant(Dates.IST);
        Direction dir = Direction.valueOf((String) doc.get("direction"));
        BigDecimal amt = new BigDecimal((String) doc.get("amount")).setScale(2, RoundingMode.UNNECESSARY);
        Category cat = Category.valueOf((String) doc.get("category"));
        String merchant = doc.get("merchant") == null ? "" : (String) doc.get("merchant");
        List<String> rawIds = (List<String>) doc.get("source_message_ids");
        List<String> ids = rawIds.stream().distinct().sorted().toList();
        return new NormalizedTxn(acct, occurredAt, dir, amt, cat, merchant, ids);
    }

    @SuppressWarnings("unchecked")
    public static Map<Category, BigDecimal> totalsFromDocument(Map<String, Object> doc) {
        Map<Category, BigDecimal> out = emptyTotals();
        if (doc == null) return out;
        Map<String, Object> map = (Map<String, Object>) doc.get("totals");
        if (map == null) return out;
        for (Category c : Category.values()) {
            Object v = map.get(c.name());
            if (v != null) {
                out.put(c, new BigDecimal(String.valueOf(v)).setScale(2, RoundingMode.UNNECESSARY));
            }
        }
        return out;
    }
}
