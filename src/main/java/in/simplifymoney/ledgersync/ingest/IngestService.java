package in.simplifymoney.ledgersync.ingest;

import in.simplifymoney.ledgersync.json.Json;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.parse.ParsedTxn;
import in.simplifymoney.ledgersync.parse.ParsedTxn.BalanceKind;
import in.simplifymoney.ledgersync.parse.Parsers;
import in.simplifymoney.ledgersync.store.InMemoryLedgerStore;
import in.simplifymoney.ledgersync.store.LedgerStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Reads a corpus of raw messages, parses transaction alerts, deduplicates
 * across re-uploads and channels (SMS + email), classifies categories
 * (TRANSFER, MICRO, SPEND, INCOME), and persists idempotently.
 */
public final class IngestService {

    private final Parsers parsers;
    private final LedgerStore store;

    public IngestService(Parsers parsers, LedgerStore store) {
        this.parsers = parsers;
        this.store = store;
    }

    public Stats ingestFile(Path corpus) throws IOException {
        List<RawMessage> messages = readCorpus(corpus);
        return ingestMessages(messages);
    }

    public Stats ingestMessages(List<RawMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return new Stats(0, 0, 0);
        }

        Map<String, Accumulator> merged = new LinkedHashMap<>();

        // Seed from previously ingested records so re-running or overlapping corpora
        // stay idempotent and can pair cross-batch transfer legs.
        if (store instanceof SqlLedgerStore sqlStore) {
            for (LedgerRecord existing : sqlStore.allIngestedRecords()) {
                mergeExisting(merged, existing);
            }
        } else {
            for (NormalizedTxn existing : store.all()) {
                mergeExisting(merged, LedgerRecord.withoutBalance(existing));
            }
        }

        int existingKeysBefore = merged.size();
        int skipped = 0;

        for (RawMessage m : messages) {
            Optional<ParsedTxn> parsed = parsers.parse(m);
            if (parsed.isEmpty()) {
                skipped++;
                continue;
            }
            mergeParsed(merged, parsed.get());
        }

        List<LedgerRecord> records = TransactionCategorizer.categorize(
                merged.values().stream().map(Accumulator::toCandidate).toList());

        int written;
        if (store instanceof SqlLedgerStore sqlStore) {
            sqlStore.replaceIngested(records);
            written = records.size() - existingKeysBefore;
        } else if (store instanceof InMemoryLedgerStore memStore) {
            memStore.replaceAllRecords(records);
            written = records.size() - existingKeysBefore;
        } else {
            int added = 0;
            java.util.Set<String> alreadyStored = new java.util.HashSet<>();
            for (NormalizedTxn t : store.all()) alreadyStored.add(TxnKey.of(t));
            for (LedgerRecord r : records) {
                if (alreadyStored.add(TxnKey.of(r.txn()))) {
                    store.save(r.txn());
                    added++;
                }
            }
            written = added;
        }

        return new Stats(messages.size(), Math.max(0, written), skipped);
    }

    /** Parse, deduplicate, and categorize messages without touching any store. */
    public List<LedgerRecord> processMessages(List<RawMessage> messages) {
        if (messages == null || messages.isEmpty()) return List.of();
        Map<String, Accumulator> merged = new LinkedHashMap<>();
        for (RawMessage m : messages) {
            parsers.parse(m).ifPresent(p -> mergeParsed(merged, p));
        }
        return TransactionCategorizer.categorize(
                merged.values().stream().map(Accumulator::toCandidate).toList());
    }

    public static List<RawMessage> readCorpus(Path corpus) throws IOException {
        List<RawMessage> out = new ArrayList<>();
        int lineNo = 0;
        try (Stream<String> lines = Files.lines(corpus)) {
            for (String line : (Iterable<String>) lines::iterator) {
                lineNo++;
                if (line.isBlank()) continue;
                try {
                    Map<String, Object> o = Json.parseObject(line);
                    String messageId = requireString(o, "message_id", lineNo);
                    String channel = requireString(o, "channel", lineNo);
                    String sender = optionalString(o, "sender");
                    OffsetDateTime receivedAt = OffsetDateTime.parse(requireString(o, "received_at", lineNo));
                    String deviceId = optionalString(o, "device_id");
                    String body = optionalString(o, "body");
                    out.add(new RawMessage(messageId, channel, sender, receivedAt, deviceId, body));
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException(
                            "Malformed JSON message at " + corpus + ":" + lineNo + ": " + e.getMessage(), e);
                }
            }
        }
        return out;
    }

    private static String requireString(Map<String, Object> o, String key, int lineNo) {
        Object v = o.get(key);
        if (!(v instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException("missing or blank field '" + key + "' on line " + lineNo);
        }
        return s;
    }

    private static String optionalString(Map<String, Object> o, String key) {
        Object v = o.get(key);
        return v instanceof String s ? s : "";
    }

    private static void mergeParsed(Map<String, Accumulator> merged, ParsedTxn p) {
        OffsetDateTime istTime = p.occurredAt().withOffsetSameInstant(Dates.IST);
        String key = TxnKey.of(p.accountLast4(), istTime, p.direction(), p.amount());
        Accumulator acc = merged.computeIfAbsent(key, k -> new Accumulator(
                p.accountLast4(), istTime, p.direction(), p.amount(), p.merchant()));
        acc.addEvidence(p.sourceMessageId(), p.merchant(), p.statedBalance(), p.balanceKind());
    }

    private static void mergeExisting(Map<String, Accumulator> merged, LedgerRecord r) {
        NormalizedTxn t = r.txn();
        OffsetDateTime istTime = t.occurredAt().withOffsetSameInstant(Dates.IST);
        String key = TxnKey.of(t.accountLast4(), istTime, t.direction(), t.amount());
        Accumulator acc = merged.computeIfAbsent(key, k -> new Accumulator(
                t.accountLast4(), istTime, t.direction(), t.amount(), t.merchant()));
        for (String id : t.sourceMessageIds()) {
            acc.addEvidence(id, t.merchant(), r.statedBalance(), r.balanceKind());
        }
    }

    private static final class Accumulator {
        private final String accountLast4;
        private final OffsetDateTime occurredAt;
        private final in.simplifymoney.ledgersync.model.Direction direction;
        private final BigDecimal amount;
        private final TreeSet<String> sourceMessageIds = new TreeSet<>();
        private String merchant;
        private BigDecimal statedBalance;
        private BalanceKind balanceKind = BalanceKind.NONE;

        Accumulator(String accountLast4, OffsetDateTime occurredAt,
                    in.simplifymoney.ledgersync.model.Direction direction,
                    BigDecimal amount, String merchant) {
            this.accountLast4 = accountLast4;
            this.occurredAt = occurredAt;
            this.direction = direction;
            this.amount = amount;
            this.merchant = merchant == null ? "" : merchant.trim();
        }

        void addEvidence(String messageId, String candidateMerchant,
                         BigDecimal candidateBalance, BalanceKind candidateKind) {
            if (messageId != null && !messageId.isBlank()) {
                sourceMessageIds.add(messageId);
            }
            if ((merchant == null || merchant.isBlank())
                    && candidateMerchant != null && !candidateMerchant.isBlank()) {
                merchant = candidateMerchant.trim();
            }
            if (candidateBalance != null) {
                BalanceKind kind = candidateKind == null ? BalanceKind.ACCOUNT_BALANCE : candidateKind;
                // Prefer ACCOUNT_BALANCE over CREDIT_LIMIT over NONE if multiple messages exist.
                if (this.statedBalance == null
                        || (this.balanceKind != BalanceKind.ACCOUNT_BALANCE
                        && kind == BalanceKind.ACCOUNT_BALANCE)) {
                    this.statedBalance = candidateBalance;
                    this.balanceKind = kind;
                }
            }
        }

        TransactionCategorizer.Candidate toCandidate() {
            return new TransactionCategorizer.Candidate(
                    accountLast4, occurredAt, direction, amount, merchant,
                    new ArrayList<>(sourceMessageIds), statedBalance, balanceKind);
        }
    }

    public record Stats(int messagesRead, int transactionsWritten, int messagesSkipped) {}
}
