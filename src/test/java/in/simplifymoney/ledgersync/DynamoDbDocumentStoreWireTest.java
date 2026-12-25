package in.simplifymoney.ledgersync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import in.simplifymoney.ledgersync.json.Json;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.store.DynamoDbDocumentStore;
import in.simplifymoney.ledgersync.store.SingleTableDocumentModel;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies DynamoDbDocumentStore over actual HTTP JSON wire calls using an
 * embedded mock DynamoDB 2012-08-10 endpoint (no Docker required).
 */
class DynamoDbDocumentStoreWireTest {

    private HttpServer server;
    private DynamoDbDocumentStore client;
    private final List<String> targetsSeen = new ArrayList<>();
    private final List<String> authHeaders = new ArrayList<>();
    private final AtomicBoolean tableExists = new AtomicBoolean(false);
    private final AtomicInteger queryPage = new AtomicInteger(0);
    private final Map<String, Map<String, Object>> store = new LinkedHashMap<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String target = exchange.getRequestHeaders().getFirst("X-Amz-Target");
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            targetsSeen.add(target);
            authHeaders.add(auth);
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, Object> req = Json.parseObject(body);

            int status = 200;
            String respJson = "{}";

            switch (target) {
                case "DynamoDB_20120810.DescribeTable" -> {
                    if (!tableExists.get()) {
                        status = 400;
                        respJson = "{\"__type\":\"com.amazonaws.dynamodb.v20120810#ResourceNotFoundException\","
                                + "\"message\":\"Table not found\"}";
                    } else {
                        respJson = "{\"Table\":{\"TableName\":\"ledger_sync\",\"TableStatus\":\"ACTIVE\"}}";
                    }
                }
                case "DynamoDB_20120810.CreateTable" -> {
                    tableExists.set(true);
                    respJson = "{\"TableDescription\":{\"TableName\":\"ledger_sync\",\"TableStatus\":\"ACTIVE\"}}";
                }
                case "DynamoDB_20120810.GetItem" -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> key = (Map<String, Object>) req.get("Key");
                    String composite = keyStr(key);
                    Map<String, Object> item = store.get(composite);
                    respJson = item == null ? "{}" : Json.write(Map.of("Item", item));
                }
                case "DynamoDB_20120810.TransactWriteItems" -> {
                    @SuppressWarnings("unchecked")
                    List<Object> items = (List<Object>) req.get("TransactItems");
                    for (Object raw : items) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> put = (Map<String, Object>) ((Map<String, Object>) raw).get("Put");
                        @SuppressWarnings("unchecked")
                        Map<String, Object> item = (Map<String, Object>) put.get("Item");
                        store.put(keyStr(item), item);
                    }
                }
                case "DynamoDB_20120810.Query" -> {
                    assertEquals(Boolean.FALSE, req.get("ScanIndexForward"));
                    assertEquals(Boolean.TRUE, req.get("ConsistentRead"));
                    List<Map<String, Object>> pageItems = new ArrayList<>();
                    int p = queryPage.getAndIncrement();
                    NormalizedTxn t1 = new NormalizedTxn("4821",
                            OffsetDateTime.of(2026, 7, 10, 12, 0, 0, 0, Dates.IST),
                            Direction.DEBIT, new BigDecimal("100.00"), Category.SPEND, "A", List.of("m1"));
                    NormalizedTxn t2 = new NormalizedTxn("4821",
                            OffsetDateTime.of(2026, 7, 9, 12, 0, 0, 0, Dates.IST),
                            Direction.DEBIT, new BigDecimal("50.00"), Category.MICRO, "UPI/B", List.of("m2"));
                    if (p == 0) {
                        pageItems.add(encode(SingleTableDocumentModel.toTxnDocument(t1)));
                        respJson = Json.write(Map.of(
                                "Items", pageItems,
                                "Count", 1,
                                "ScannedCount", 1,
                                "LastEvaluatedKey", Map.of("PK", Map.of("S", "p1"), "SK", Map.of("S", "s1"))));
                    } else {
                        pageItems.add(encode(SingleTableDocumentModel.toTxnDocument(t2)));
                        respJson = Json.write(Map.of(
                                "Items", pageItems,
                                "Count", 1,
                                "ScannedCount", 1));
                    }
                }
                default -> {
                    status = 400;
                    respJson = "{\"message\":\"unexpected target " + target + "\"}";
                }
            }

            byte[] out = respJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/x-amz-json-1.0");
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        int port = server.getAddress().getPort();
        client = new DynamoDbDocumentStore("http://127.0.0.1:" + port, "ledger_sync", "ap-south-1", "local", "local");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void speaksValidSigV4CreatesTableTransactsAtomicallyAndPaginatesQuery() {
        client.ensureTableExists();
        assertTrue(tableExists.get());
        assertTrue(targetsSeen.contains("DynamoDB_20120810.DescribeTable"));
        assertTrue(targetsSeen.contains("DynamoDB_20120810.CreateTable"));

        // Verify SigV4 header shape
        assertTrue(authHeaders.get(0).startsWith("AWS4-HMAC-SHA256 Credential=local/"));
        assertTrue(authHeaders.get(0).contains("SignedHeaders=content-type;host;x-amz-date;x-amz-target"));

        // Save transaction -> TransactWriteItems writes TXN + TOTALS + MSG_REF atomically
        NormalizedTxn txn = new NormalizedTxn("4821",
                OffsetDateTime.of(2026, 7, 4, 20, 24, 0, 0, Dates.IST),
                Direction.DEBIT, new BigDecimal("2499.50"), Category.SPEND, "AMAZON PAY", List.of("m-87"));
        client.save(txn);
        assertEquals(1, targetsSeen.stream().filter("DynamoDB_20120810.TransactWriteItems"::equals).count());

        // Re-save identical transaction -> skips redundant write
        client.save(txn);
        assertEquals(1, targetsSeen.stream().filter("DynamoDB_20120810.TransactWriteItems"::equals).count());

        // Q2 categoryTotals returns exact BigDecimal
        Map<Category, BigDecimal> totals = client.categoryTotals("4821");
        assertEquals(new BigDecimal("2499.50"), totals.get(Category.SPEND));
        assertEquals(1, client.lastMetrics().examined());
        assertEquals(1, client.lastMetrics().returned());

        // Q3 byMessageId hits denormalized MSG_REF
        Optional<NormalizedTxn> found = client.byMessageId("m-87");
        assertTrue(found.isPresent());
        assertEquals("AMAZON PAY", found.get().merchant());
        assertEquals(1, client.lastMetrics().examined());
        assertEquals(1, client.lastMetrics().returned());

        // Q1 paginates across LastEvaluatedKey and accumulates ScannedCount/Count
        List<NormalizedTxn> month = client.forAccountMonth("4821", YearMonth.of(2026, 7));
        assertEquals(2, month.size());
        assertEquals(2, client.lastMetrics().examined());
        assertEquals(2, client.lastMetrics().returned());
        assertFalse(queryPage.get() < 2);
    }

    @SuppressWarnings("unchecked")
    private static String keyStr(Map<String, Object> item) {
        String pk = (String) ((Map<String, Object>) item.get("PK")).get("S");
        String sk = (String) ((Map<String, Object>) item.get("SK")).get("S");
        return pk + "||" + sk;
    }

    private static Map<String, Object> encode(Map<String, Object> doc) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : doc.entrySet()) {
            Object v = e.getValue();
            if (v instanceof String s) out.put(e.getKey(), Map.of("S", s));
            else if (v instanceof List<?> list) {
                List<Object> arr = new ArrayList<>();
                for (Object i : list) arr.add(Map.of("S", String.valueOf(i)));
                out.put(e.getKey(), Map.of("L", arr));
            }
        }
        return out;
    }
}
