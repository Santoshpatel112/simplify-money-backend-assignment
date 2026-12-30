package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.json.Json;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.store.SingleTableDocumentModel.QueryMetrics;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * DynamoDB DocumentStore using JDK 17's HttpClient and DynamoDB's official
 * 2012-08-10 JSON wire protocol with AWS SigV4 signing.
 *
 * Works against both `docker compose up` (amazon/dynamodb-local) and AWS
 * DynamoDB without adding external SDK jars, so ./verify.sh stays pure JDK.
 *
 * Environment variables:
 *  - DYNAMODB_ENDPOINT (default http://localhost:8000)
 *  - DYNAMODB_TABLE    (default ledger_sync)
 *  - AWS_REGION        (default ap-south-1)
 *  - AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY (dummy defaults for local only)
 */
public final class DynamoDbDocumentStore implements InspectableDocumentStore {

    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private final URI endpoint;
    private final String tableName;
    private final String region;
    private final String accessKey;
    private final String secretKey;
    private final HttpClient http;
    private QueryMetrics lastMetrics = new QueryMetrics(0, 0);

    public DynamoDbDocumentStore() {
        this(
                env("DYNAMODB_ENDPOINT", "http://localhost:8000"),
                env("DYNAMODB_TABLE", "ledger_sync"),
                env("AWS_REGION", "ap-south-1"),
                env("AWS_ACCESS_KEY_ID", "local"),
                env("AWS_SECRET_ACCESS_KEY", "local"));
    }

    public DynamoDbDocumentStore(String endpointUrl, String tableName,
                                 String region, String accessKey, String secretKey) {
        this.endpoint = URI.create(endpointUrl);
        this.tableName = tableName;
        this.region = region;
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    /** Creates the single table with PK (S) and SK (S) if it does not already exist. */
    public void ensureTableExists() {
        Map<String, Object> desc = new LinkedHashMap<>();
        desc.put("TableName", tableName);
        try {
            invoke("DescribeTable", desc);
            return;
        } catch (DynamoDbException e) {
            if (!e.getMessage().contains("ResourceNotFoundException")) {
                throw e;
            }
        }

        Map<String, Object> create = new LinkedHashMap<>();
        create.put("TableName", tableName);
        create.put("BillingMode", "PAY_PER_REQUEST");
        create.put("AttributeDefinitions", List.of(
                Map.of("AttributeName", "PK", "AttributeType", "S"),
                Map.of("AttributeName", "SK", "AttributeType", "S")));
        create.put("KeySchema", List.of(
                Map.of("AttributeName", "PK", "KeyType", "HASH"),
                Map.of("AttributeName", "SK", "KeyType", "RANGE")));
        invoke("CreateTable", create);
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<NormalizedTxn> forAccountMonth(String accountLast4, YearMonth month) {
        List<NormalizedTxn> out = new ArrayList<>();
        long totalScanned = 0;
        long totalCount = 0;
        Map<String, Object> lastKey = null;

        do {
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("TableName", tableName);
            req.put("KeyConditionExpression", "PK = :pk AND begins_with(SK, :prefix)");
            req.put("ExpressionAttributeValues", Map.of(
                    ":pk", attrS(SingleTableDocumentModel.monthPk(accountLast4, month)),
                    ":prefix", attrS("TXN#")));
            req.put("ScanIndexForward", false);
            req.put("ConsistentRead", true);
            if (lastKey != null) req.put("ExclusiveStartKey", lastKey);

            Map<String, Object> resp = invoke("Query", req);
            totalScanned += numberField(resp, "ScannedCount");
            totalCount += numberField(resp, "Count");

            List<Object> items = (List<Object>) resp.getOrDefault("Items", List.of());
            for (Object raw : items) {
                out.add(SingleTableDocumentModel.fromDocument(fromAttributeMap((Map<String, Object>) raw)));
            }
            lastKey = (Map<String, Object>) resp.get("LastEvaluatedKey");
        } while (lastKey != null && !lastKey.isEmpty());

        lastMetrics = new QueryMetrics(totalScanned, totalCount);
        return out;
    }

    @Override
    public Map<Category, BigDecimal> categoryTotals(String accountLast4) {
        Map<String, Object> doc = getItem(
                SingleTableDocumentModel.totalsPk(accountLast4),
                SingleTableDocumentModel.totalsSk());
        if (doc == null) {
            lastMetrics = new QueryMetrics(0, 0);
            return SingleTableDocumentModel.emptyTotals();
        }
        lastMetrics = new QueryMetrics(1, 1);
        return SingleTableDocumentModel.totalsFromDocument(doc);
    }

    @Override
    public Optional<NormalizedTxn> byMessageId(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            lastMetrics = new QueryMetrics(0, 0);
            return Optional.empty();
        }
        Map<String, Object> doc = getItem(
                SingleTableDocumentModel.messagePk(messageId),
                SingleTableDocumentModel.messageSk());
        if (doc == null) {
            lastMetrics = new QueryMetrics(0, 0);
            return Optional.empty();
        }
        lastMetrics = new QueryMetrics(1, 1);
        return Optional.of(SingleTableDocumentModel.fromDocument(doc));
    }

    @Override
    public void save(NormalizedTxn txn) {
        String pk = SingleTableDocumentModel.monthPk(
                txn.accountLast4(),
                YearMonth.from(txn.occurredAt().withOffsetSameInstant(Dates.IST)));
        String sk = SingleTableDocumentModel.txnSk(txn);

        Map<String, Object> existingDoc = getItem(pk, sk);
        NormalizedTxn effective = txn;
        Map<Category, BigDecimal> totals = SingleTableDocumentModel.totalsFromDocument(
                getItem(SingleTableDocumentModel.totalsPk(txn.accountLast4()),
                        SingleTableDocumentModel.totalsSk()));

        if (existingDoc == null) {
            totals.put(txn.category(), totals.get(txn.category()).add(txn.amount()));
        } else {
            NormalizedTxn existing = SingleTableDocumentModel.fromDocument(existingDoc);
            TreeSet<String> mergedIds = new TreeSet<>(existing.sourceMessageIds());
            mergedIds.addAll(txn.sourceMessageIds());
            String merchant = !txn.merchant().isBlank() ? txn.merchant() : existing.merchant();
            effective = new NormalizedTxn(
                    txn.accountLast4(),
                    txn.occurredAt().withOffsetSameInstant(Dates.IST),
                    txn.direction(),
                    txn.amount(),
                    txn.category(),
                    merchant,
                    new ArrayList<>(mergedIds));
            if (existing.category() == effective.category()
                    && existing.merchant().equals(effective.merchant())
                    && existing.sourceMessageIds().equals(effective.sourceMessageIds())) {
                return; // already stored identically; avoid redundant writes
            }
            if (existing.category() != effective.category()) {
                totals.put(existing.category(), totals.get(existing.category()).subtract(existing.amount()));
                totals.put(effective.category(), totals.get(effective.category()).add(effective.amount()));
            }
        }

        List<Map<String, Object>> docsToWrite = new ArrayList<>();
        docsToWrite.add(SingleTableDocumentModel.toTxnDocument(effective));
        docsToWrite.add(SingleTableDocumentModel.toTotalsDocument(effective.accountLast4(), totals));
        for (String msgId : effective.sourceMessageIds()) {
            docsToWrite.add(SingleTableDocumentModel.toMessageRefDocument(msgId, effective));
        }

        // Write TXN + TOTALS + MSG_REF atomically when within DynamoDB's 100-item transaction limit.
        if (docsToWrite.size() <= 100) {
            List<Object> transactItems = new ArrayList<>(docsToWrite.size());
            for (Map<String, Object> doc : docsToWrite) {
                Map<String, Object> put = new LinkedHashMap<>();
                put.put("TableName", tableName);
                put.put("Item", toAttributeMap(doc));
                transactItems.add(Map.of("Put", put));
            }
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("TransactItems", transactItems);
            invoke("TransactWriteItems", req);
        } else {
            for (Map<String, Object> doc : docsToWrite) {
                putItem(doc);
            }
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<NormalizedTxn> allTransactions() {
        List<NormalizedTxn> out = new ArrayList<>();
        Map<String, Object> lastKey = null;
        do {
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("TableName", tableName);
            req.put("FilterExpression", "entity_type = :t");
            req.put("ExpressionAttributeValues", Map.of(":t", attrS(SingleTableDocumentModel.ENTITY_TXN)));
            if (lastKey != null) req.put("ExclusiveStartKey", lastKey);
            Map<String, Object> resp = invoke("Scan", req);
            List<Object> items = (List<Object>) resp.getOrDefault("Items", List.of());
            for (Object raw : items) {
                out.add(SingleTableDocumentModel.fromDocument(fromAttributeMap((Map<String, Object>) raw)));
            }
            lastKey = (Map<String, Object>) resp.get("LastEvaluatedKey");
        } while (lastKey != null && !lastKey.isEmpty());
        return out;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Set<String> knownAccounts() {
        Set<String> accounts = new TreeSet<>();
        Map<String, Object> lastKey = null;
        do {
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("TableName", tableName);
            req.put("FilterExpression", "entity_type = :t OR entity_type = :tot");
            req.put("ExpressionAttributeValues", Map.of(
                    ":t", attrS(SingleTableDocumentModel.ENTITY_TXN),
                    ":tot", attrS(SingleTableDocumentModel.ENTITY_TOTALS)));
            if (lastKey != null) req.put("ExclusiveStartKey", lastKey);
            Map<String, Object> resp = invoke("Scan", req);
            List<Object> items = (List<Object>) resp.getOrDefault("Items", List.of());
            for (Object raw : items) {
                Map<String, Object> doc = fromAttributeMap((Map<String, Object>) raw);
                Object acct = doc.get("account_last4");
                if (acct instanceof String s) accounts.add(s);
            }
            lastKey = (Map<String, Object>) resp.get("LastEvaluatedKey");
        } while (lastKey != null && !lastKey.isEmpty());
        return accounts;
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> rawItems() {
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, Object> lastKey = null;
        do {
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("TableName", tableName);
            req.put("ConsistentRead", true);
            if (lastKey != null) req.put("ExclusiveStartKey", lastKey);
            Map<String, Object> resp = invoke("Scan", req);
            List<Object> items = (List<Object>) resp.getOrDefault("Items", List.of());
            for (Object raw : items) {
                out.add(fromAttributeMap((Map<String, Object>) raw));
            }
            lastKey = (Map<String, Object>) resp.get("LastEvaluatedKey");
        } while (lastKey != null && !lastKey.isEmpty());
        return out;
    }

    /**
     * Bulk-loads items using DynamoDB BatchWriteItem (25 items per request),
     * retrying any UnprocessedItems. Used by the 100k benchmark against
     * DynamoDB Local.
     */
    @SuppressWarnings("unchecked")
    public void batchPutDocuments(List<Map<String, Object>> docs) {
        final int batchSize = 25;
        for (int i = 0; i < docs.size(); i += batchSize) {
            List<Map<String, Object>> slice = docs.subList(i, Math.min(i + batchSize, docs.size()));
            List<Object> requests = new ArrayList<>(slice.size());
            for (Map<String, Object> doc : slice) {
                requests.add(Map.of("PutRequest", Map.of("Item", toAttributeMap(doc))));
            }
            Map<String, Object> requestItems = new LinkedHashMap<>();
            requestItems.put(tableName, requests);
            int attempts = 0;
            while (!requestItems.isEmpty()) {
                Map<String, Object> resp = invoke("BatchWriteItem", Map.of("RequestItems", requestItems));
                Map<String, Object> unprocessed = (Map<String, Object>) resp.get("UnprocessedItems");
                if (unprocessed == null || unprocessed.isEmpty()) break;
                requestItems = unprocessed;
                if (++attempts > 10) {
                    throw new DynamoDbException("BatchWriteItem exceeded retry limit with unprocessed items");
                }
            }
        }
    }

    /** Deletes the table if it exists (useful for clean benchmark runs). */
    public void deleteTableIfExists() {
        try {
            invoke("DeleteTable", Map.of("TableName", tableName));
        } catch (DynamoDbException e) {
            if (!e.getMessage().contains("ResourceNotFoundException")) {
                throw e;
            }
        }
    }

    @Override
    public QueryMetrics lastMetrics() {
        return lastMetrics;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> getItem(String pk, String sk) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("TableName", tableName);
        req.put("Key", Map.of("PK", attrS(pk), "SK", attrS(sk)));
        req.put("ConsistentRead", true);
        Map<String, Object> resp = invoke("GetItem", req);
        Map<String, Object> item = (Map<String, Object>) resp.get("Item");
        return item == null ? null : fromAttributeMap(item);
    }

    private void putItem(Map<String, Object> doc) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("TableName", tableName);
        req.put("Item", toAttributeMap(doc));
        invoke("PutItem", req);
    }

    private Map<String, Object> invoke(String action, Map<String, Object> payload) {
        try {
            String body = Json.write(payload);
            byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
            Instant now = Instant.now();
            String amzDate = AMZ_DATE.format(now);
            String dateStamp = DATE_STAMP.format(now);
            String target = "DynamoDB_20120810." + action;
            String host = endpoint.getHost() + (endpoint.getPort() > 0 ? ":" + endpoint.getPort() : "");
            String payloadHash = sha256Hex(bodyBytes);

            String canonicalHeaders = "content-type:application/x-amz-json-1.0\n"
                    + "host:" + host + "\n"
                    + "x-amz-date:" + amzDate + "\n"
                    + "x-amz-target:" + target + "\n";
            String signedHeaders = "content-type;host;x-amz-date;x-amz-target";
            String canonicalRequest = "POST\n/\n\n" + canonicalHeaders + "\n" + signedHeaders + "\n" + payloadHash;
            String credentialScope = dateStamp + "/" + region + "/dynamodb/aws4_request";
            String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + credentialScope + "\n"
                    + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
            byte[] signingKey = getSignatureKey(secretKey, dateStamp, region, "dynamodb");
            String signature = toHex(hmacSha256(signingKey, stringToSign));
            String auth = "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + credentialScope
                    + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;

            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-amz-json-1.0")
                    .header("X-Amz-Target", target)
                    .header("X-Amz-Date", amzDate)
                    .header("Authorization", auth)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes))
                    .build();

            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                throw new DynamoDbException("DynamoDB " + action + " failed ("
                        + response.statusCode() + "): " + response.body());
            }
            return response.body().isBlank() ? Map.of() : Json.parseObject(response.body());
        } catch (DynamoDbException e) {
            throw e;
        } catch (Exception e) {
            throw new DynamoDbException("DynamoDB " + action + " error against " + endpoint + ": " + e.getMessage(), e);
        }
    }

    private static Map<String, Object> attrS(String v) {
        return Map.of("S", v);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toAttributeMap(Map<String, Object> doc) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : doc.entrySet()) {
            out.put(e.getKey(), toAttributeValue(e.getValue()));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toAttributeValue(Object v) {
        if (v == null) return Map.of("NULL", true);
        if (v instanceof String s) return Map.of("S", s);
        if (v instanceof Boolean b) return Map.of("BOOL", b);
        if (v instanceof Number n) return Map.of("N", String.valueOf(n));
        if (v instanceof List<?> list) {
            List<Object> converted = new ArrayList<>(list.size());
            for (Object item : list) converted.add(toAttributeValue(item));
            return Map.of("L", converted);
        }
        if (v instanceof Map<?, ?> map) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                m.put(String.valueOf(entry.getKey()), toAttributeValue(entry.getValue()));
            }
            return Map.of("M", m);
        }
        return Map.of("S", String.valueOf(v));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fromAttributeMap(Map<String, Object> attrs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : attrs.entrySet()) {
            out.put(e.getKey(), fromAttributeValue((Map<String, Object>) e.getValue()));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Object fromAttributeValue(Map<String, Object> val) {
        if (val.containsKey("S")) return val.get("S");
        if (val.containsKey("N")) return new BigDecimal(String.valueOf(val.get("N")));
        if (val.containsKey("BOOL")) return val.get("BOOL");
        if (val.containsKey("NULL")) return null;
        if (val.containsKey("L")) {
            List<Object> list = (List<Object>) val.get("L");
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) out.add(fromAttributeValue((Map<String, Object>) item));
            return out;
        }
        if (val.containsKey("M")) {
            return fromAttributeMap((Map<String, Object>) val.get("M"));
        }
        return null;
    }

    private static long numberField(Map<String, Object> resp, String field) {
        Object v = resp.get(field);
        if (v instanceof BigDecimal bd) return bd.longValue();
        if (v instanceof Number n) return n.longValue();
        return 0L;
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v;
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return toHex(md.digest(bytes));
    }

    private static byte[] hmacSha256(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] getSignatureKey(String key, String dateStamp, String region, String service)
            throws Exception {
        byte[] kDate = hmacSha256(("AWS4" + key).getBytes(StandardCharsets.UTF_8), dateStamp);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, service);
        return hmacSha256(kService, "aws4_request");
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public static final class DynamoDbException extends RuntimeException {
        public DynamoDbException(String message) { super(message); }
        public DynamoDbException(String message, Throwable cause) { super(message, cause); }
    }
}
