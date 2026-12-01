package cloud.jengu.dbo.tenant;

import cloud.jengu.dbo.core.api.Domains;
import cloud.jengu.dbo.work.Run;
import cloud.jengu.dbo.work.Runs;
import cloud.jengu.dbo.work.WorkModel;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A place's finished runs, let go once its tenant has them, as its records
 * are.
 *
 * <p>A run goes once it is over, its latest version is marked held by the
 * tenant, and it ended longer ago than its step keeps the runs it starts — or,
 * for a step that declares no time, than the operator keeps them. Removed
 * whole, history with it: what a copy of a place costs is what it holds, and
 * a place a month old held two gigabytes of run history beside a hundred and
 * fifty megabytes of records.
 *
 * <p>Kept whatever its age: a run still open, one not yet home, one with an
 * item still open, and one that open work names. What the store does on a
 * place for itself never goes home, so it is never marked and never let go
 * here.
 */
final class FinishedRunsAtAPlace {

    /** Before every id, where a page from the first starts. */
    private static final String FIRST = "00000000-0000-0000-0000-000000000000";

    /** How many runs one page reads, and one deletion takes at most. */
    static final int AT_ONCE = 500;

    private FinishedRunsAtAPlace() {
    }

    /**
     * Lets go of the place's runs that are over, home and past their keeping.
     *
     * @param keeps     by step code, how long the step keeps the runs it starts
     * @param otherwise how long a run of any other step is kept
     * @param now       the moment their keeping is measured to
     * @param budget    how long one call reads and deletes for, so a backlog
     *                  drains over several
     * @return how many runs went
     */
    static int letGo(DataSource database, Runs runs, Map<String, Duration> keeps,
            Duration otherwise, Instant now, Duration budget) {
        Duration shortest = keeps.values().stream().reduce(otherwise,
                (one, other) -> one.compareTo(other) <= 0 ? one : other);
        Set<String> needed = runs.namedByOpenWork();
        long until = System.nanoTime() + budget.toNanos();
        String tables = Domains.tables(WorkModel.DOMAIN);
        String history = Domains.historyTables(WorkModel.DOMAIN);
        int removed = 0;
        String after = FIRST;
        while (System.nanoTime() < until) {
            Map<String, Instant> home = new java.util.LinkedHashMap<>();
            try (Connection c = database.getConnection();
                 PreparedStatement ps = c.prepareStatement("""
                         SELECT d.id::text, d.last_updated FROM %1$s_data d
                         JOIN %1$s_held_elsewhere m
                           ON m.object_id = d.id AND m.version_id = d.version_id
                         WHERE d.type = ? AND d.last_updated < ? AND d.id > ?::uuid
                         ORDER BY d.id
                         LIMIT %2$d""".formatted(tables, AT_ONCE))) {
                ps.setString(1, WorkModel.TYPE);
                ps.setTimestamp(2, Timestamp.from(now.minus(shortest)));
                ps.setString(3, after);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        home.put(rs.getString(1), rs.getTimestamp(2).toInstant());
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("could not read which runs the place holds "
                        + "home", e);
            }
            if (home.isEmpty()) {
                break;
            }
            List<String> going = new ArrayList<>();
            for (Map.Entry<String, Instant> candidate : home.entrySet()) {
                after = candidate.getKey();
                Run run = runs.byId(candidate.getKey()).orElse(null);
                if (run == null || run.open()
                        || needed.contains(WorkModel.TYPE + "/" + candidate.getKey())) {
                    continue;
                }
                Duration keep = keeps.getOrDefault(run.process() + "." + run.step(), otherwise);
                if (!candidate.getValue().plus(keep).isBefore(now)
                        || runs.items(run).stream().anyMatch(Run::open)) {
                    continue;
                }
                going.add(candidate.getKey());
            }
            if (!going.isEmpty()) {
                remove(database, tables, history, going);
                removed += going.size();
            }
            if (home.size() < AT_ONCE) {
                break;
            }
        }
        return removed;
    }

    /**
     * A page of the place's runs that are over and whose latest version is
     * not marked held by its tenant, of the processes it hands home, each
     * as {@code Run/id/version key}: what a place that handed them before
     * marking asks its tenant about, by the key the tenant files them under.
     *
     * @param after the id the last page ended at, or null from the first
     */
    static Page unmarked(DataSource database, Runs runs, Set<String> processes, String after,
            int limit) {
        String tables = Domains.tables(WorkModel.DOMAIN);
        Map<String, Long> unmarked = new java.util.LinkedHashMap<>();
        try (Connection c = database.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT d.id::text, d.version_id FROM %1$s_data d
                     WHERE d.type = ? AND d.id > ?::uuid
                       AND NOT EXISTS (SELECT 1 FROM %1$s_held_elsewhere m
                                       WHERE m.object_id = d.id AND m.version_id >= d.version_id)
                     ORDER BY d.id
                     LIMIT ?""".formatted(tables))) {
            ps.setString(1, WorkModel.TYPE);
            ps.setString(2, after == null ? FIRST : after);
            ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    unmarked.put(rs.getString(1), rs.getLong(2));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not read which runs the place holds "
                    + "unmarked", e);
        }
        List<String> asked = new ArrayList<>();
        String last = null;
        for (Map.Entry<String, Long> candidate : unmarked.entrySet()) {
            last = candidate.getKey();
            runs.byId(candidate.getKey())
                    .filter(run -> !run.open() && processes.contains(run.process()))
                    .ifPresent(run -> asked.add(WorkModel.TYPE + "/" + candidate.getKey() + "/"
                            + candidate.getValue() + " " + run.key()));
        }
        return new Page(asked, unmarked.size() < limit ? null : last);
    }

    /**
     * @param asked what to ask the tenant about
     * @param next  where the next page starts, or null once there is none
     */
    record Page(List<String> asked, String next) {
    }

    /** The runs from state and history, with what is said of them, in one transaction. */
    private static void remove(DataSource database, String tables, String history,
            List<String> ids) {
        try (Connection c = database.getConnection()) {
            c.setAutoCommit(false);
            try {
                for (String sql : List.of(
                        "DELETE FROM %s_held_elsewhere WHERE object_id = ANY(?::uuid[])"
                                .formatted(tables),
                        "DELETE FROM %s_kept_on_the_place WHERE object_id = ANY(?::uuid[])"
                                .formatted(tables),
                        "DELETE FROM %s_history WHERE id = ANY(?::uuid[])".formatted(history),
                        "DELETE FROM %s_identifier WHERE object_id = ANY(?::uuid[])"
                                .formatted(tables),
                        "DELETE FROM %s_reference WHERE owner_id = ANY(?::uuid[])"
                                .formatted(tables),
                        "DELETE FROM %s_data WHERE id = ANY(?::uuid[])".formatted(tables))) {
                    try (PreparedStatement ps = c.prepareStatement(sql)) {
                        ps.setArray(1, c.createArrayOf("text", ids.toArray()));
                        ps.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the place's finished runs could not be let go", e);
        }
    }
}
