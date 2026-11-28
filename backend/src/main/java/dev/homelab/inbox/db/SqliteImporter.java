package dev.homelab.inbox.db;

import dev.homelab.inbox.conversation.ConversationStore;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.Consumer;
import org.flywaydb.core.Flyway;

/**
 * One-off load of the old SQLite {@code inbox.db} into the PostgreSQL database {@code inbox} (H-023 B5).
 *
 * <p>SQLite is opened read-only (SQLITE_OPEN_READONLY) and read in one read transaction, so the copy is one consistent
 * snapshot and the live Python inbox is never blocked or changed. PostgreSQL gets everything in one transaction: the
 * tables are locked, must all be empty (else nothing is written), are filled, compared by row count with the SQLite
 * snapshot, and only then the identity sequences are reset and the transaction is committed. Any failure or count
 * mismatch rolls back.
 *
 * <p>{@link Mode#FINAL} is the last import of the cut-over (H-028 X1b): by then the conversation, the refusals, the
 * approvals and the {@code switch:*} keys are Java's (H-024 M4) and already in PostgreSQL, and {@code inbox.db} may no
 * longer have those tables. It loads only the tables the Python inbox still owned ({@link #FINAL_TABLES}, which must be
 * empty in PostgreSQL) and the {@code kv} rows that are not Java's ({@code switch:*}, {@code store:*}). Those other keys
 * were Python's until the cut-over (Java's scheduler, the only other writer, is off before it), so SQLite's value
 * overwrites one PostgreSQL already has; the overwritten keys are reported. It refuses unless the conversation store
 * was moved first (the marker {@code store:conversation}). The Java-owned tables are not touched.
 */
public final class SqliteImporter {

    /** The nine tables of {@code V1__baseline.sql}, in load order. */
    static final List<String> TABLES = List.of("tasks", "job_runs", "job_state", "drafts", "skill_prs", "kv",
            "conversation", "conversation_refusals", "approvals");

    /** The tables {@link Mode#FINAL} loads whole: the ones only the Python inbox wrote until the cut-over. */
    static final List<String> FINAL_TABLES = List.of("tasks", "job_runs", "job_state", "drafts", "skill_prs");

    /** The {@code kv} keys that are Java's since H-024 M4 (switches, store markers): {@link Mode#FINAL} skips them. */
    static final String JAVA_KV = "key LIKE '" + ConversationImporter.SWITCH_LIKE + "' OR key LIKE 'store:%'";

    /** {@code FULL}: all nine tables into an empty database (B5). {@code FINAL}: the cut-over's last import. */
    public enum Mode { FULL, FINAL }

    private static final int BATCH = 500;

    /** Target already holds data: nothing was written. */
    public static final class TargetNotEmptyException extends RuntimeException {
        TargetNotEmptyException(String message) {
            super(message);
        }
    }

    /** Row counts differ (or the import failed): everything was rolled back. */
    public static final class ImportFailedException extends RuntimeException {
        ImportFailedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Rows per table, SQLite and PostgreSQL. */
    public record Counts(Map<String, Long> sqlite, Map<String, Long> postgres, List<String> overwrittenKv) {
        public Counts(Map<String, Long> sqlite, Map<String, Long> postgres) {
            this(sqlite, postgres, List.of());
        }
    }

    private final String sqlitePath;
    private final String pgUrl;
    private final String pgUser;
    private final String pgPassword;
    private final Consumer<Connection> beforeCompare;
    private final Mode mode;

    public SqliteImporter(String sqlitePath, String pgUrl, String pgUser, String pgPassword) {
        this(sqlitePath, pgUrl, pgUser, pgPassword, Mode.FULL);
    }

    public SqliteImporter(String sqlitePath, String pgUrl, String pgUser, String pgPassword, Mode mode) {
        this(sqlitePath, pgUrl, pgUser, pgPassword, mode, c -> { });
    }

    /** {@code beforeCompare} runs in the import transaction after the load; the tests use it to force a mismatch. */
    SqliteImporter(String sqlitePath, String pgUrl, String pgUser, String pgPassword,
            Consumer<Connection> beforeCompare) {
        this(sqlitePath, pgUrl, pgUser, pgPassword, Mode.FULL, beforeCompare);
    }

    SqliteImporter(String sqlitePath, String pgUrl, String pgUser, String pgPassword, Mode mode,
            Consumer<Connection> beforeCompare) {
        this.mode = mode;
        this.sqlitePath = sqlitePath;
        this.pgUrl = pgUrl;
        this.pgUser = pgUser;
        this.pgPassword = pgPassword;
        this.beforeCompare = beforeCompare;
    }

    public Counts run() throws SQLException {
        // The schema is the Flyway baseline: apply it when the database is new (a no-op when it is already there).
        Flyway.configure().dataSource(pgUrl, pgUser, pgPassword).load().migrate();

        Properties sqliteProps = new Properties();
        sqliteProps.setProperty("open_mode", "1"); // SQLITE_OPEN_READONLY
        try (Connection lite = DriverManager.getConnection("jdbc:sqlite:" + sqlitePath, sqliteProps);
                Connection pg = DriverManager.getConnection(pgUrl, pgUser, pgPassword)) {
            lite.setAutoCommit(false); // one read transaction: counts and rows come from the same snapshot
            pg.setAutoCommit(false);
            try {
                Counts counts = load(lite, pg);
                pg.commit();
                return counts;
            } catch (TargetNotEmptyException e) {
                pg.rollback();
                throw e;
            } catch (ImportFailedException e) {
                pg.rollback();
                throw e;
            } catch (SQLException | RuntimeException e) {
                pg.rollback();
                throw new ImportFailedException("import failed, rolled back: " + e.getMessage(), e);
            } finally {
                lite.rollback(); // ends the read transaction; there is nothing to write
            }
        }
    }

    private Counts load(Connection lite, Connection pg) throws SQLException {
        if (mode == Mode.FINAL) {
            return loadFinal(lite, pg);
        }
        Map<String, List<Col>> targetColumns = new LinkedHashMap<>();
        for (String table : TABLES) {
            targetColumns.put(table, pgColumns(pg, table));
        }
        checkSqliteTables(lite, targetColumns);

        try (Statement s = pg.createStatement()) {
            s.execute("LOCK TABLE " + String.join(", ", TABLES) + " IN ACCESS EXCLUSIVE MODE");
        }
        for (String table : TABLES) {
            long n = count(pg, table);
            if (n != 0) {
                throw new TargetNotEmptyException("target is not empty: " + table + " has " + n
                        + " rows; refusing to import (nothing was written)");
            }
        }

        Map<String, Long> sqliteCounts = new LinkedHashMap<>();
        for (String table : TABLES) {
            sqliteCounts.put(table, count(lite, table));
            copy(lite, pg, table, targetColumns.get(table));
        }
        beforeCompare.accept(pg);

        Map<String, Long> pgCounts = new LinkedHashMap<>();
        StringBuilder mismatches = new StringBuilder();
        for (String table : TABLES) {
            long inPg = count(pg, table);
            pgCounts.put(table, inPg);
            if (inPg != sqliteCounts.get(table)) {
                mismatches.append("MISMATCH ").append(table).append(": sqlite=").append(sqliteCounts.get(table))
                        .append(" postgres=").append(inPg).append('\n');
            }
        }
        if (mismatches.length() > 0) {
            throw new ImportFailedException(mismatches + "rolled back, nothing was imported", null);
        }
        resetIdentities(pg, targetColumns);
        return new Counts(sqliteCounts, pgCounts);
    }

    /** {@link Mode#FINAL}: the five Python tables whole (target empty), then the non-Java {@code kv} rows. */
    private Counts loadFinal(Connection lite, Connection pg) throws SQLException {
        Map<String, List<Col>> all = new LinkedHashMap<>();
        for (String table : TABLES) {
            all.put(table, pgColumns(pg, table));
        }
        List<String> present = sqliteTables(lite);
        for (String t : present) {
            if (!all.containsKey(t)) {
                throw new IllegalStateException("SQLite has a table that is not imported: " + t);
            }
        }
        List<String> load = new ArrayList<>(FINAL_TABLES);
        load.add("kv");
        for (String t : load) {
            if (!present.contains(t)) {
                throw new IllegalStateException("SQLite has no table " + t);
            }
            checkColumns(lite, t, all.get(t));
        }
        try (Statement s = pg.createStatement()) {
            s.execute("LOCK TABLE " + String.join(", ", load) + " IN ACCESS EXCLUSIVE MODE");
        }
        try (PreparedStatement ps = pg.prepareStatement("SELECT 1 FROM kv WHERE key = ?")) {
            ps.setString(1, ConversationStore.MARKER);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("the conversation store is not Java's yet (no " + ConversationStore.MARKER
                            + " in kv): run import-conversation first, or use the full import into an empty database");
                }
            }
        }
        for (String table : FINAL_TABLES) {
            long n = count(pg, table);
            if (n != 0) {
                throw new TargetNotEmptyException("target is not empty: " + table + " has " + n
                        + " rows; refusing to import (nothing was written)");
            }
        }
        Map<String, Long> sqliteCounts = new LinkedHashMap<>();
        Map<String, Long> pgCounts = new LinkedHashMap<>();
        StringBuilder mismatches = new StringBuilder();
        for (String table : FINAL_TABLES) {
            long n = count(lite, table);
            sqliteCounts.put(table, n);
            copy(lite, pg, table, all.get(table));
        }
        beforeCompare.accept(pg);
        for (String table : FINAL_TABLES) {
            long inPg = count(pg, table);
            pgCounts.put(table, inPg);
            if (inPg != sqliteCounts.get(table)) {
                mismatches.append("MISMATCH ").append(table).append(": sqlite=").append(sqliteCounts.get(table))
                        .append(" postgres=").append(inPg).append('\n');
            }
        }
        // kv: the keys that are not Java's were Python's until now, so SQLite's value wins. Afterwards every such key
        // must have SQLite's value in PostgreSQL.
        Map<String, String> wanted = new LinkedHashMap<>();
        try (Statement read = lite.createStatement();
                ResultSet rs = read.executeQuery("SELECT key, value FROM kv WHERE NOT (" + JAVA_KV + ") ORDER BY key")) {
            while (rs.next()) {
                Object v = rs.getObject(2);
                if (v instanceof byte[]) {
                    throw new IllegalStateException("blob in text column kv.value key " + rs.getString(1));
                }
                wanted.put(rs.getString(1), v == null ? null : v.toString());
            }
        }
        List<String> overwritten = new ArrayList<>();
        try (PreparedStatement old = pg.prepareStatement("SELECT value FROM kv WHERE key = ?");
                PreparedStatement put = pg.prepareStatement(
                        "INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value")) {
            for (var e : wanted.entrySet()) {
                old.setString(1, e.getKey());
                try (ResultSet rs = old.executeQuery()) {
                    if (rs.next() && !java.util.Objects.equals(rs.getString(1), e.getValue())) {
                        overwritten.add(e.getKey());
                    }
                }
                put.setString(1, e.getKey());
                put.setString(2, e.getValue());
                put.executeUpdate();
            }
        }
        long kvSame = 0;
        try (PreparedStatement has = pg.prepareStatement("SELECT value FROM kv WHERE key = ?")) {
            for (var e : wanted.entrySet()) {
                has.setString(1, e.getKey());
                try (ResultSet rs = has.executeQuery()) {
                    if (rs.next() && java.util.Objects.equals(rs.getString(1), e.getValue())) {
                        kvSame++;
                    }
                }
            }
        }
        sqliteCounts.put("kv (not Java's)", (long) wanted.size());
        pgCounts.put("kv (not Java's)", kvSame);
        if (kvSame != wanted.size()) {
            mismatches.append("MISMATCH kv: ").append(wanted.size() - kvSame)
                    .append(" key(s) of SQLite without SQLite's value in PostgreSQL\n");
        }
        if (mismatches.length() > 0) {
            throw new ImportFailedException(mismatches + "rolled back, nothing was imported", null);
        }
        Map<String, List<Col>> identities = new LinkedHashMap<>();
        FINAL_TABLES.forEach(t -> identities.put(t, all.get(t)));
        resetIdentities(pg, identities);
        return new Counts(sqliteCounts, pgCounts, overwritten);
    }

    private static List<String> sqliteTables(Connection lite) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Statement s = lite.createStatement();
                ResultSet rs = s.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' "
                        + "AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\'")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        return tables;
    }

    private static void checkColumns(Connection lite, String table, List<Col> target) throws SQLException {
        List<String> known = target.stream().map(Col::name).toList();
        for (String c : sqliteColumns(lite, table)) {
            if (!known.contains(c)) {
                throw new IllegalStateException("SQLite column " + table + "." + c + " does not exist in PostgreSQL");
            }
        }
    }

    private record Col(String name, String type, boolean identity) {
    }

    private static List<Col> pgColumns(Connection pg, String table) throws SQLException {
        List<Col> cols = new ArrayList<>();
        try (PreparedStatement ps = pg.prepareStatement("SELECT column_name, data_type, is_identity "
                + "FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = ? "
                + "ORDER BY ordinal_position")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cols.add(new Col(rs.getString(1), rs.getString(2), "YES".equals(rs.getString(3))));
                }
            }
        }
        if (cols.isEmpty()) {
            throw new IllegalStateException("table " + table + " is missing in PostgreSQL (Flyway baseline not applied?)");
        }
        return cols;
    }

    /** Every SQLite table must be one of the nine and have no column PostgreSQL lacks: else data would be dropped. */
    private static void checkSqliteTables(Connection lite, Map<String, List<Col>> target) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Statement s = lite.createStatement();
                ResultSet rs = s.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' "
                        + "AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\'")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        for (String t : tables) {
            if (!target.containsKey(t)) {
                throw new IllegalStateException("SQLite has a table that is not imported: " + t);
            }
        }
        for (String t : TABLES) {
            if (!tables.contains(t)) {
                throw new IllegalStateException("SQLite has no table " + t);
            }
            List<String> known = target.get(t).stream().map(Col::name).toList();
            for (String c : sqliteColumns(lite, t)) {
                if (!known.contains(c)) {
                    throw new IllegalStateException("SQLite column " + t + "." + c + " does not exist in PostgreSQL");
                }
            }
        }
    }

    private static List<String> sqliteColumns(Connection lite, String table) throws SQLException {
        List<String> cols = new ArrayList<>();
        try (Statement s = lite.createStatement(); ResultSet rs = s.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
        }
        return cols;
    }

    private static long count(Connection c, String table) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT count(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void copy(Connection lite, Connection pg, String table, List<Col> targetCols) throws SQLException {
        // Columns SQLite lacks (an older schema) keep their PostgreSQL default.
        List<String> inSqlite = sqliteColumns(lite, table);
        List<Col> cols = targetCols.stream().filter(c -> inSqlite.contains(c.name())).toList();
        String names = String.join(", ", cols.stream().map(Col::name).toList());
        String marks = String.join(", ", cols.stream().map(c -> "?").toList());
        // The old ids are kept: identity columns are BY DEFAULT, but say so explicitly.
        String overriding = cols.stream().anyMatch(Col::identity) ? " OVERRIDING SYSTEM VALUE" : "";
        String insert = "INSERT INTO " + table + " (" + names + ")" + overriding + " VALUES (" + marks + ")";
        try (Statement read = lite.createStatement();
                ResultSet rs = read.executeQuery("SELECT " + names + " FROM " + table);
                PreparedStatement ps = pg.prepareStatement(insert)) {
            int pending = 0;
            long row = 0;
            while (rs.next()) {
                row++;
                for (int i = 0; i < cols.size(); i++) {
                    bind(ps, i + 1, cols.get(i), rs.getObject(i + 1), table, row);
                }
                ps.addBatch();
                if (++pending == BATCH) {
                    ps.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) {
                ps.executeBatch();
            }
        }
    }

    /** SQLite is dynamically typed: a value that does not fit the PostgreSQL column fails loudly, never converts. */
    private static void bind(PreparedStatement ps, int i, Col col, Object v, String table, long row)
            throws SQLException {
        String where = table + "." + col.name() + " row " + row;
        switch (col.type()) {
            case "text" -> {
                if (v == null) {
                    ps.setNull(i, java.sql.Types.VARCHAR);
                } else if (v instanceof byte[]) {
                    throw new IllegalStateException("blob in text column " + where);
                } else {
                    ps.setString(i, v.toString());
                }
            }
            case "integer" -> {
                if (v == null) {
                    ps.setNull(i, java.sql.Types.INTEGER);
                } else if (v instanceof Number n && !(v instanceof Double) && !(v instanceof Float)
                        && n.longValue() >= Integer.MIN_VALUE && n.longValue() <= Integer.MAX_VALUE) {
                    ps.setInt(i, n.intValue());
                } else {
                    throw new IllegalStateException("value " + v + " does not fit integer column " + where);
                }
            }
            case "double precision" -> {
                if (v == null) {
                    ps.setNull(i, java.sql.Types.DOUBLE);
                } else if (v instanceof Number n) {
                    ps.setDouble(i, n.doubleValue());
                } else {
                    throw new IllegalStateException("value " + v + " is not a number in column " + where);
                }
            }
            default -> throw new IllegalStateException("unsupported column type " + col.type() + " in " + where);
        }
    }

    /** The next generated id must come after the imported ones (setval is not transactional: done last). */
    private static void resetIdentities(Connection pg, Map<String, List<Col>> columns) throws SQLException {
        for (var e : columns.entrySet()) {
            for (Col c : e.getValue()) {
                if (c.identity()) {
                    String sql = "SELECT setval(pg_get_serial_sequence('" + e.getKey() + "', '" + c.name() + "'), "
                            + "coalesce(max(" + c.name() + "), 0) + 1, false) FROM " + e.getKey();
                    try (Statement s = pg.createStatement()) {
                        s.execute(sql);
                    }
                }
            }
        }
    }
}
