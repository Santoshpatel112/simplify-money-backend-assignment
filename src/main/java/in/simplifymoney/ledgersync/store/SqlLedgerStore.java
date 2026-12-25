package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.ingest.LedgerRecord;
import in.simplifymoney.ledgersync.ingest.TxnKey;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.ParsedTxn.BalanceKind;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The store this service has used since it was written: a single relational
 * table, reached over plain JDBC.
 *
 * The driver is a runtime dependency (see build.gradle) - this class compiles
 * against the JDK alone.
 */
public final class SqlLedgerStore implements LedgerStore, AutoCloseable {

    private static final String URL_PREFIX = "jdbc:h2:";
    private final Connection conn;

    public SqlLedgerStore(Path dbFile) {
        try {
            this.conn = DriverManager.getConnection(
                    URL_PREFIX + dbFile.toAbsolutePath() + ";MODE=PostgreSQL", "sa", "");
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "could not open the ledger database at " + dbFile
                            + " (is the H2 driver on the runtime classpath?)", e);
        }
    }

    /** Applies every db/migration/V*.sql in filename order. */
    public void migrate(Path migrationDir) {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS schema_history ("
                    + "  filename VARCHAR(200) PRIMARY KEY,"
                    + "  applied_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");

            List<Path> files;
            try (var s = Files.list(migrationDir)) {
                files = s.filter(p -> p.getFileName().toString().endsWith(".sql")).sorted().toList();
            }
            for (Path f : files) {
                String name = f.getFileName().toString();
                try (PreparedStatement q = conn.prepareStatement(
                        "SELECT 1 FROM schema_history WHERE filename = ?")) {
                    q.setString(1, name);
                    try (ResultSet rs = q.executeQuery()) {
                        if (rs.next()) continue;
                    }
                }
                String sql = Files.readString(f);
                for (String stmt : sql.split(";")) {
                    if (!stmt.isBlank()) st.execute(stmt);
                }
                try (PreparedStatement ins = conn.prepareStatement(
                        "INSERT INTO schema_history(filename) VALUES (?)")) {
                    ins.setString(1, name);
                    ins.executeUpdate();
                }
                System.out.println("applied " + name);
            }
        } catch (Exception e) {
            throw new IllegalStateException("migration failed", e);
        }
    }

    @Override
    public void save(NormalizedTxn t) {
        boolean hasV3 = hasColumn("origin");
        String sql = hasV3
                ? "INSERT INTO ledger(account_last4, occurred_at, direction, amount,"
                        + " category, merchant, source_message_ids, txn_key, origin)"
                        + " VALUES (?,?,?,?,?,?,?,?,?)"
                : "INSERT INTO ledger(account_last4, occurred_at, direction, amount,"
                        + " category, merchant, source_message_ids)"
                        + " VALUES (?,?,?,?,?,?,?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, t.accountLast4());
            ps.setString(2, t.occurredAt().toString());
            ps.setString(3, t.direction().name());
            ps.setBigDecimal(4, t.amount());
            ps.setString(5, t.category().name());
            ps.setString(6, t.merchant());
            ps.setString(7, String.join(",", t.sourceMessageIds()));
            if (hasV3) {
                ps.setString(8, TxnKey.of(t));
                ps.setString(9, "legacy");
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("could not save " + t, e);
        }
    }

    /**
     * Atomically replaces all origin='ingest' rows while leaving legacy V2__seed.sql
     * rows completely untouched. Ensures re-running ingest is 100% idempotent.
     */
    public void replaceIngested(List<LedgerRecord> records) {
        if (!hasColumn("origin")) {
            throw new IllegalStateException("V3 migration required before idempotent ingest");
        }
        boolean oldAutoCommit;
        try {
            oldAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement del = conn.prepareStatement(
                        "DELETE FROM ledger WHERE origin = 'ingest'")) {
                    del.executeUpdate();
                }
                try (PreparedStatement ins = conn.prepareStatement(
                        "INSERT INTO ledger(account_last4, occurred_at, direction, amount,"
                                + " category, merchant, source_message_ids,"
                                + " balance_after, balance_kind, txn_key, origin)"
                                + " VALUES (?,?,?,?,?,?,?,?,?,?, 'ingest')")) {
                    for (LedgerRecord r : records) {
                        NormalizedTxn t = r.txn();
                        ins.setString(1, t.accountLast4());
                        ins.setString(2, t.occurredAt().toString());
                        ins.setString(3, t.direction().name());
                        ins.setBigDecimal(4, t.amount());
                        ins.setString(5, t.category().name());
                        ins.setString(6, t.merchant());
                        ins.setString(7, String.join(",", t.sourceMessageIds()));
                        if (r.statedBalance() != null) {
                            ins.setBigDecimal(8, r.statedBalance());
                        } else {
                            ins.setNull(8, Types.DECIMAL);
                        }
                        ins.setString(9, r.balanceKind().name());
                        ins.setString(10, TxnKey.of(t));
                        ins.addBatch();
                    }
                    ins.executeBatch();
                }
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(oldAutoCommit);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not persist ingested ledger records", e);
        }
    }

    @Override
    public List<NormalizedTxn> all() {
        List<NormalizedTxn> out = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT account_last4, occurred_at, direction, amount, category,"
                             + " merchant, source_message_ids FROM ledger ORDER BY occurred_at, id")) {
            while (rs.next()) {
                out.add(readTxn(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not read the ledger", e);
        }
        return out;
    }

    /** Returns only origin='ingest' records including bank-stated balance metadata. */
    public List<LedgerRecord> allIngestedRecords() {
        if (!hasColumn("origin")) return List.of();
        List<LedgerRecord> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT account_last4, occurred_at, direction, amount, category,"
                        + " merchant, source_message_ids, balance_after, balance_kind"
                        + " FROM ledger WHERE origin = 'ingest' ORDER BY occurred_at, id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                NormalizedTxn txn = readTxn(rs);
                BigDecimal bal = rs.getBigDecimal(8);
                if (bal != null) bal = bal.setScale(2);
                String kindStr = rs.getString(9);
                BalanceKind kind = (kindStr == null || kindStr.isBlank())
                        ? BalanceKind.NONE : BalanceKind.valueOf(kindStr);
                out.add(new LedgerRecord(txn, bal, kind));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not read ingested ledger records", e);
        }
        return out;
    }

    public List<NormalizedTxn> allIngested() {
        return allIngestedRecords().stream().map(LedgerRecord::txn).toList();
    }

    public long countByOrigin(String origin) {
        if (!hasColumn("origin")) return "legacy".equals(origin) ? count() : 0L;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM ledger WHERE origin = ?")) {
            ps.setString(1, origin);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not count origin " + origin, e);
        }
    }

    private static NormalizedTxn readTxn(ResultSet rs) throws SQLException {
        return new NormalizedTxn(
                rs.getString(1),
                OffsetDateTime.parse(rs.getString(2)),
                Direction.valueOf(rs.getString(3)),
                rs.getBigDecimal(4).setScale(2),
                Category.valueOf(rs.getString(5)),
                rs.getString(6),
                Arrays.stream(rs.getString(7).split(","))
                        .filter(s -> !s.isBlank()).sorted().toList());
    }

    private boolean hasColumn(String columnName) {
        try {
            DatabaseMetaData md = conn.getMetaData();
            try (ResultSet rs = md.getColumns(null, null, "LEDGER", columnName.toUpperCase())) {
                if (rs.next()) return true;
            }
            try (ResultSet rs = md.getColumns(null, null, "ledger", columnName.toLowerCase())) {
                return rs.next();
            }
        } catch (SQLException e) {
            return false;
        }
    }

    @Override
    public long count() {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM ledger")) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException e) {
            throw new IllegalStateException("could not count the ledger", e);
        }
    }

    public BigDecimal sumAmounts() {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT SUM(amount) FROM ledger")) {
            return rs.next() && rs.getBigDecimal(1) != null
                    ? rs.getBigDecimal(1).setScale(2) : BigDecimal.ZERO.setScale(2);
        } catch (SQLException e) {
            throw new IllegalStateException("could not total the ledger", e);
        }
    }

    @Override
    public void close() {
        try { conn.close(); } catch (SQLException ignored) { }
    }
}
