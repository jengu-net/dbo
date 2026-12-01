package cloud.jengu.dbo.tenant;

import cloud.jengu.dbo.work.Run;
import cloud.jengu.dbo.work.Runs;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;

/**
 * A place letting go of the work it finished, as it lets go of records: a run that is over, has gone home — nothing of
 * it left on the place's work feed to send — and whose parent is not still open, once it is older than the place keeps
 * runs. Removed whole, its history, identifiers and links with it, as a self-starting step's runs are
 * ({@link SelfStarting#letGo}).
 *
 * <p>Its tenant holds what went home; the place's copy of finished work is a cost — of its disk, and of every copy of
 * it — and grows with what the place does. A run still open, or not yet home, is kept whatever its age; the parts of a
 * lasting run stay as long as it does.
 */
final class PlaceRuns {

    /** How long a place keeps a finished run by default: the operator's to change. */
    static final Duration KEEP = Duration.ofDays(7);
    /** How many runs one batch looks at, and lets go of at most. */
    static final int BATCH = 500;
    /** How many batches one pass takes at most, so a backlog drains over passes and each stays short. */
    static final int BATCHES = 20;

    private final String tenant;
    private final DataSource database;
    private final Runs runs;
    private final Duration keep;
    private final Clock clock;

    PlaceRuns(String tenant, DataSource database, Runs runs, Duration keep, Clock clock) {
        this.tenant = tenant;
        this.database = database;
        this.runs = runs;
        this.keep = keep;
        this.clock = clock;
    }

    /**
     * One pass: the finished runs older than the place keeps them, home and with no open parent, let go.
     *
     * @return how many runs went
     */
    int letGo() {
        int removed = 0;
        Set<String> kept = new HashSet<>();
        for (int batch = 0; batch < BATCHES; batch++) {
            List<Run> finished = runs.finished(clock.instant().minus(keep), BATCH + kept.size());
            List<String> going = new ArrayList<>();
            List<Run> candidates = finished.stream().filter(run -> !kept.contains(run.id())).toList();
            if (candidates.isEmpty()) {
                break;
            }
            Set<String> unsent = unsent(candidates);
            for (Run run : candidates) {
                if (unsent.contains(run.id()) || parentOpen(run)) {
                    kept.add(run.id());
                } else {
                    going.add(run.id());
                }
            }
            if (!going.isEmpty()) {
                remove(going);
                removed += going.size();
            }
            if (candidates.size() < BATCH) {
                break;
            }
        }
        return removed;
    }

    /** Whether a run's parent is still open: its parts go when it does. A parent let go already is not open. */
    private boolean parentOpen(Run run) {
        return run.parent() != null && runs.byKey(run.parent()).map(Run::open).orElse(false);
    }

    /** The runs, of these, with something still on the place's work feed: not home yet. */
    private Set<String> unsent(List<Run> candidates) {
        Set<String> unsent = new HashSet<>();
        String tables = cloud.jengu.dbo.core.api.Domains.tables(cloud.jengu.dbo.work.WorkModel.DOMAIN);
        try (Connection c = database.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT DISTINCT object_id::text FROM %s_outbox WHERE object_id = ANY(?::uuid[])"
                                .formatted(tables))) {
            ps.setArray(1, c.createArrayOf("text", candidates.stream().map(Run::id).toArray()));
            try (ResultSet row = ps.executeQuery()) {
                while (row.next()) {
                    unsent.add(row.getString(1));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(tenant + ": what of its finished runs is still to go home could not be read",
                    e);
        }
        return unsent;
    }

    private void remove(List<String> going) {
        String tables = cloud.jengu.dbo.core.api.Domains.tables(cloud.jengu.dbo.work.WorkModel.DOMAIN);
        String history = cloud.jengu.dbo.core.api.Domains.historyTables(cloud.jengu.dbo.work.WorkModel.DOMAIN);
        try (Connection c = database.getConnection()) {
            c.setAutoCommit(false);
            try {
                for (String sql : List.of(
                        "DELETE FROM %s_history WHERE id = ANY(?::uuid[])".formatted(history),
                        "DELETE FROM %s_identifier WHERE object_id = ANY(?::uuid[])".formatted(tables),
                        "DELETE FROM %s_reference WHERE owner_id = ANY(?::uuid[])".formatted(tables),
                        "DELETE FROM %s_data WHERE id = ANY(?::uuid[])".formatted(tables))) {
                    try (PreparedStatement ps = c.prepareStatement(sql)) {
                        ps.setArray(1, c.createArrayOf("text", going.toArray()));
                        ps.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(tenant + ": its finished runs could not be let go", e);
        }
    }
}
