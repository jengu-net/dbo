package cloud.jengu.dbo.postgres;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A statement of the schema, made so that what is already there takes no lock. */
final class SchemaChange {

    // The JDK's logger: this bundle resolves with nothing beside dbo-core, and a host routes it to its own log.
    private static final System.Logger LOG = System.getLogger("dbo.schema");

    /** A column added where missing: the table, the column. */
    private static final Pattern ADD_COLUMN =
            Pattern.compile("ALTER TABLE (\\S+) ADD COLUMN IF NOT EXISTS (\\S+) .*", Pattern.DOTALL);
    /** An index made where missing: its name, the table it is on. */
    private static final Pattern CREATE_INDEX =
            Pattern.compile("CREATE (?:UNIQUE )?INDEX IF NOT EXISTS (\\S+) ON (\\S+).*", Pattern.DOTALL);

    /** How long a change waits for its table before it lets go and says who holds it. */
    private static final String LOCK_WAIT = "2s";

    private SchemaChange() {
    }

    /**
     * Runs a statement of the schema. A column or index that is already there is looked up rather than asked for
     * again: {@code ADD COLUMN IF NOT EXISTS} takes the table's exclusive lock even when the column exists, so on
     * every start it queued behind any long read of the table — a query of the node this one replaced, still
     * running — and every statement after it queued behind it. Where a change is really made, it waits for its
     * table a short while at a time, lets go between tries so the table's readers are not held behind it, and says
     * who holds the table.
     */
    static void apply(Connection c, String ddl) throws SQLException {
        Matcher column = ADD_COLUMN.matcher(ddl);
        Matcher index = CREATE_INDEX.matcher(ddl);
        if (column.matches() && hasColumn(c, column.group(1), column.group(2))) {
            return;
        }
        if (index.matches() && hasIndex(c, index.group(1), index.group(2))) {
            return;
        }
        if (!column.matches() && !index.matches()) {
            run(c, ddl);
            return;
        }
        String table = column.matches() ? column.group(1) : index.group(2);
        long since = System.nanoTime();
        for (int tried = 1; ; tried++) {
            run(c, "SET lock_timeout = '" + LOCK_WAIT + "'");
            try {
                run(c, ddl);
                if (tried > 1) {
                    LOG.log(System.Logger.Level.WARNING, "schema change made after waiting {0} s for {1}: {2}",
                            (System.nanoTime() - since) / 1_000_000_000L, table, ddl);
                }
                return;
            } catch (SQLException e) {
                if (!"55P03".equals(e.getSQLState())) {
                    throw e;
                }
                LOG.log(System.Logger.Level.WARNING, "schema change waits for {0}, held by {1}: {2}", table,
                        holders(c, table), ddl);
            } finally {
                run(c, "RESET lock_timeout");
            }
            try {
                Thread.sleep(1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("interrupted waiting for " + table, e);
            }
        }
    }

    private static void run(Connection c, String sql) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.execute();
        }
    }

    private static boolean hasColumn(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM pg_attribute WHERE attrelid = to_regclass(?) AND attname = ? AND NOT attisdropped")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean hasIndex(Connection c, String index, String table) throws SQLException {
        int dot = table.indexOf('.');
        String qualified = dot < 0 || index.contains(".") ? index : table.substring(0, dot + 1) + index;
        try (PreparedStatement ps = c.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            ps.setString(1, qualified);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    /** Who holds a table: each session's pid, state and how long its statement has run — never the statement. */
    private static String holders(Connection c, String table) {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT string_agg(a.pid || ' ' || coalesce(a.state, '?') || ' '
                       || coalesce(extract(epoch FROM now() - a.query_start)::int || 's', '?'), ', ')
                FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid
                WHERE l.relation = to_regclass(?) AND l.granted AND a.pid <> pg_backend_pid()""")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                String held = rs.next() ? rs.getString(1) : null;
                return held == null ? "nobody now" : held;
            }
        } catch (SQLException e) {
            return "(not known: " + e.getSQLState() + ")";
        }
    }
}
