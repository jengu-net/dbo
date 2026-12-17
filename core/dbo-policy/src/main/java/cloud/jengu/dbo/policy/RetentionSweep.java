package cloud.jengu.dbo.policy;

import cloud.jengu.dbo.core.api.Domains;
import cloud.jengu.dbo.work.Failure;
import cloud.jengu.dbo.work.Run;
import cloud.jengu.dbo.work.Runs;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The declarative removal timeframe, executed (§15.3): objects whose LAST
 * version is older than the type's {@code removeAfter} are removed from
 * state AND history — the one sanctioned mutation of history, and every
 * removal is audited (target id + rule, never the data). Idempotent; run
 * at tenant bring-up (which makes a restored pre-sweep archive come up
 * already swept) and periodically thereafter.
 *
 * <p>It is a <b>sweep</b> in the run model's sense: one durable run
 * per tenant domain, found rather than started, and every pass is a checkpoint
 * on it. A rule that cannot be applied stays open as an item until a pass stops
 * finding it — so a person fixes the world and the next round closes the card
 * (REQ-DBO-PROC-CLOSE-BY-RE-EVALUATION), rather than a count being returned to
 * a caller who has already gone.
 *
 * <p><b>A place removes nothing its tenant does not hold.</b> A place keeps
 * working with its origin away, and a type declared to go after two weeks
 * would otherwise go, on a place cut off for three, before it ever reached the
 * tenant. So on a place a record goes only once its latest version is held
 * elsewhere — marked so, or a copy that came from elsewhere — and a record
 * changed since it was marked waits for the new version: its history goes home
 * whole before any of it is let go. {@code removeAfterHeldElsewhere} lets a
 * node go further and remove what is held elsewhere that long after the mark.
 * On a place that is whatever the record's floor: the tenant holding it keeps
 * {@code keepAtLeast}, under the same declaration, which is how a place holding
 * its tenant's ten-year floor keeps a small disk.
 */
public final class RetentionSweep {

    /** What this sweep is, in the catalogue every run names. */
    public static final String PROCESS = "dbo.policy.retention";

    /** Its one step: the removal itself. */
    public static final String STEP = "remove";

    private final DataSource ds;
    private final String domain;
    private final TenantPolicies policies;
    private final PolicyObjectStore auditSink;
    private final Runs runs;
    private final boolean atAPlace;
    private final Windows windows;

    /** Where the keys content of a kind is sealed under are kept, one per day. */
    @FunctionalInterface
    public interface Windows {

        /**
         * Destroys the kind's keys for every day before the one given.
         *
         * @return the days whose keys were destroyed now
         */
        List<java.time.LocalDate> destroyBefore(String kind, java.time.LocalDate day);
    }

    /** A sweep on the node the tenant's own records are kept on. */
    public RetentionSweep(DataSource dataSource, String domain, TenantPolicies policies,
            PolicyObjectStore auditSink, Runs runs) {
        this(dataSource, domain, policies, auditSink, runs, false);
    }

    /**
     * @param atAPlace whether this node serves a place of the tenant, which keeps
     *                 content for the kind's window at a place rather than at the
     *                 tenant
     */
    public RetentionSweep(DataSource dataSource, String domain, TenantPolicies policies,
            PolicyObjectStore auditSink, Runs runs, boolean atAPlace) {
        this(dataSource, domain, policies, auditSink, runs, atAPlace, null);
    }

    /**
     * @param windows where the tenant keeps the keys content of its kinds is sealed
     *                to its window under, or null for a tenant that holds no keys
     */
    public RetentionSweep(DataSource dataSource, String domain, TenantPolicies policies,
            PolicyObjectStore auditSink, Runs runs, boolean atAPlace, Windows windows) {
        this.windows = windows;
        this.ds = dataSource;
        this.domain = domain;
        this.policies = policies;
        this.auditSink = auditSink;
        this.runs = runs;
        this.atAPlace = atAPlace;
    }

    /**
     * One pass over the sweep.
     *
     * <p>A rule that fails does not stop the ones after it: the pass records
     * what it could not do and carries on, because a sweep that abandons the
     * round on the first fault leaves everything after that rule unswept for as
     * long as the fault lasts.
     *
     * @return ids removed this pass
     */
    public int sweepOnce() {
        Run sweep = runs.sweep(PROCESS, STEP, domain, List.of(domain));
        Runs.Pass pass = runs.pass(sweep);
        int removed = 0;
        // Everything this pass audits is part of this run, so the removals are
        // reachable from the run rather than only from the ids they name.
        cloud.jengu.dbo.core.api.Caller.setRun(sweep.key());
        try {
            // Asked once a pass: what work still to be done is over stays,
            // whatever the bound, until that work ends.
            needed = runs.namedByOpenWork();
            for (Map.Entry<String, TenantPolicies.Retention> rule : policies.retention().entrySet()) {
                String type = rule.getKey();
                TenantPolicies.Retention bounds = rule.getValue();
                List<List<String>> claims;
                try {
                    claims = claimsOf(type, bounds);
                } catch (RuntimeException e) {
                    pass.item(type, Failure.of(e), String.valueOf(e.getMessage()));
                    continue;
                }
                for (List<String> claimed : claims) {
                    TenantPolicies.Retention held = bounds.heldBy(claimed);
                    try {
                        if (held.removeAfter() != null) {
                            removed += sweepType(type, claimed, bounds.profiles().keySet(),
                                    held.removeAfter());
                        }
                        if (held.removeAfterHeldElsewhere() != null) {
                            removed += sweepHeldElsewhere(type, claimed,
                                    bounds.profiles().keySet(), held);
                        }
                    } catch (RuntimeException e) {
                        pass.item(claimed.isEmpty() ? type : type + " " + claimed,
                                Failure.of(e), String.valueOf(e.getMessage()));
                    }
                }
            }
            for (Map.Entry<String, TenantPolicies.ContentKind> kind
                    : policies.content().entrySet()) {
                try {
                    removed += sweepContent(kind.getKey(), kind.getValue().keep(atAPlace));
                    if (kind.getValue().sealedToWindow() && windows != null) {
                        destroyWindows(kind.getKey(), kind.getValue().keep(atAPlace));
                    }
                } catch (RuntimeException e) {
                    pass.item("content " + kind.getKey(), Failure.of(e),
                            String.valueOf(e.getMessage()));
                }
            }
        } finally {
            cloud.jengu.dbo.core.api.Caller.clearRun();
        }
        pass.counted("removed", removed).done();
        return removed;
    }

    /**
     * Content of a kind put longer ago than its window, removed and audited
     * by key and rule as a record is — never with what it held.
     */
    private int sweepContent(String kind, java.time.Duration keep) {
        List<String> expired = new ArrayList<>();
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     DELETE FROM state.blob WHERE key IN (
                       SELECT key FROM state.blob WHERE kind = ? AND written_at < ? LIMIT 500)
                     RETURNING key::text""")) {
            ps.setString(1, kind);
            ps.setTimestamp(2, java.sql.Timestamp.from(Instant.now().minus(keep)));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    expired.add(rs.getString(1));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("retention sweep failed for content '" + kind + "'",
                    e);
        }
        // One act, one entry, naming each it removed: a kind kept a day lets go of thousands a day.
        auditSink.recordAll("retention-remove", "Binary", expired,
                "kind=" + kind + " keep=" + keep + (atAPlace ? " at a place" : ""));
        return expired.size();
    }

    /**
     * The kind's keys for every day whose window has passed for the last of
     * its content, destroyed and audited by kind and day.
     *
     * <p>After the rows, as the backstop rather than the removal: content put
     * on a day has gone by the time its day's key is, and what the key's
     * destruction reaches is every copy no sweep can — a backup taken last
     * month, a replica, an archive somebody kept.
     */
    private void destroyWindows(String kind, java.time.Duration keep) {
        java.time.LocalDate passed = java.time.LocalDate.ofInstant(Instant.now().minus(keep),
                java.time.ZoneOffset.UTC);
        for (java.time.LocalDate day : windows.destroyBefore(kind, passed)) {
            auditSink.record("retention-key-destroyed", "Binary", kind + "/" + day,
                    "kind=" + kind + " keep=" + keep + (atAPlace ? " at a place" : ""));
        }
    }

    /**
     * Which of the type's profiles with bounds of their own its records claim
     * together, among records old enough for the shortest ceiling the rule
     * declares to reach: each set once, the empty one for records claiming none.
     *
     * <p>Read from the profiles as the envelope indexed them, whatever version
     * each record claims, so a payload sealed behind the membrane is never
     * opened to ask.
     */
    private List<List<String>> claimsOf(String typeName, TenantPolicies.Retention bounds) {
        // A mark comes after the version it marks, so a record a mark lets go
        // of is older than that bound too.
        java.time.Duration shortest = null;
        List<TenantPolicies.Retention> rules = new ArrayList<>(bounds.profiles().values());
        rules.add(bounds);
        for (TenantPolicies.Retention rule : rules) {
            for (java.time.Duration ceiling : java.util.Arrays.asList(rule.removeAfter(),
                    rule.removeAfterHeldElsewhere())) {
                if (ceiling != null && (shortest == null || ceiling.compareTo(shortest) < 0)) {
                    shortest = ceiling;
                }
            }
        }
        List<List<String>> claims = new ArrayList<>();
        if (shortest == null) {
            return claims;
        }
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT DISTINCT %s
                     FROM %s_data d
                     WHERE type = ? AND last_updated < ?""".formatted(CLAIMED,
                     Domains.tables(domain)))) {
            ps.setArray(1, c.createArrayOf("text", bounds.profiles().keySet().toArray()));
            ps.setString(2, typeName);
            ps.setTimestamp(3, java.sql.Timestamp.from(Instant.now().minus(shortest)));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    claims.add(List.of((String[]) rs.getArray(1).getArray()));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("retention sweep could not read which profiles "
                    + typeName + " claims", e);
        }
        return claims;
    }

    /** The type's profiles with bounds of their own a record claims, in order. */
    private static final String CLAIMED = """
            ARRAY(SELECT DISTINCT split_part(p ->> 'v', '|', 1)
                  FROM jsonb_array_elements(coalesce(d.envelope -> '_profile', '[]'::jsonb)) p
                  WHERE split_part(p ->> 'v', '|', 1) = ANY (?)
                  ORDER BY 1)""";

    /**
     * Records of a type claiming exactly these of its profiles with bounds of
     * their own, older than the ceiling they are held to, removed and audited.
     *
     * @param claimed the profiles, in order; none for the type's own rule
     * @param ruled   the profiles within the type with bounds of their own
     */
    private int sweepType(String typeName, List<String> claimed, java.util.Set<String> ruled,
            java.time.Duration removeAfter) {
        Instant ceiling = Instant.now().minus(removeAfter);
        List<String> expired = new ArrayList<>();
        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT id FROM %s_data d
                    WHERE type = ? AND last_updated < ? AND %s = ?::text[]%s
                      AND d.id::text <> ALL(?::text[])
                    LIMIT 500""".formatted(Domains.tables(domain), CLAIMED,
                    atAPlace ? HELD_ELSEWHERE.formatted(Domains.tables(domain),
                            Domains.tables(domain)) : ""))) {
                ps.setString(1, typeName);
                ps.setTimestamp(2, java.sql.Timestamp.from(ceiling));
                ps.setArray(3, c.createArrayOf("text", ruled.toArray()));
                ps.setArray(4, c.createArrayOf("text", claimed.toArray()));
                ps.setArray(5, c.createArrayOf("text", neededOf(typeName)));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        expired.add(rs.getString(1));
                    }
                }
            }
            remove(c, typeName, expired, "removeAfter=" + removeAfter + claimed.stream()
                    .map(profile -> " profile=" + profile)
                    .collect(java.util.stream.Collectors.joining()));
        } catch (SQLException e) {
            throw new IllegalStateException("retention sweep failed for " + typeName, e);
        }
        return expired.size();
    }

    /**
     * On a place, where a record's latest version is held elsewhere: marked
     * at that version or a later one, or a copy that came from elsewhere.
     */
    private static final String HELD_ELSEWHERE = """

              AND (EXISTS (SELECT 1 FROM %s_held_elsewhere m
                           WHERE m.object_id = d.id AND m.version_id >= d.version_id)
                   OR EXISTS (SELECT 1 FROM %s_sync_origin o WHERE o.object_id = d.id))""";

    /**
     * Records of a type claiming exactly these of its profiles whose latest
     * version was marked held elsewhere longer ago than the bound, and that
     * are past their floor, removed and audited.
     */
    private int sweepHeldElsewhere(String typeName, List<String> claimed,
            java.util.Set<String> ruled, TenantPolicies.Retention held) {
        java.time.Duration bound = held.removeAfterHeldElsewhere();
        Instant now = Instant.now();
        List<String> released = new ArrayList<>();
        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT d.id FROM %1$s_data d
                    WHERE d.type = ?
                      AND (EXISTS (SELECT 1 FROM %1$s_held_elsewhere m
                                   WHERE m.object_id = d.id AND m.version_id = d.version_id
                                     AND m.marked_at < ?)
                           -- Declined by the tenant, as it holds its own in its place:
                           -- held there as surely as a mark says, and never handed again.
                           OR EXISTS (SELECT 1 FROM %1$s_kept_on_the_place k
                                      WHERE k.object_id = d.id AND k.version_id = d.version_id
                                        AND k.declined_at < ?))
                      AND d.last_updated < ?
                      AND %2$s = ?::text[]
                      AND d.id::text <> ALL(?::text[])
                    LIMIT 500""".formatted(Domains.tables(domain), CLAIMED))) {
                ps.setString(1, typeName);
                ps.setTimestamp(2, java.sql.Timestamp.from(now.minus(bound)));
                ps.setTimestamp(3, java.sql.Timestamp.from(now.minus(bound)));
                // On a place the floor is kept by the tenant holding the
                // record, which is bound by the same declaration; anywhere
                // else keepAtLeast holds against this as against everything.
                ps.setTimestamp(4, java.sql.Timestamp.from(held.keepAtLeast() == null
                        || atAPlace ? now : now.minus(held.keepAtLeast())));
                ps.setArray(5, c.createArrayOf("text", ruled.toArray()));
                ps.setArray(6, c.createArrayOf("text", claimed.toArray()));
                ps.setArray(7, c.createArrayOf("text", neededOf(typeName)));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        released.add(rs.getString(1));
                    }
                }
            }
            remove(c, typeName, released, "removeAfterHeldElsewhere=" + bound
                    + (held.keepAtLeast() == null ? "" : " keepAtLeast=" + held.keepAtLeast()
                            + (atAPlace ? " met elsewhere" : ""))
                    + claimed.stream().map(profile -> " profile=" + profile)
                    .collect(java.util.stream.Collectors.joining()));
        } catch (SQLException e) {
            throw new IllegalStateException("retention sweep failed for " + typeName
                    + " held elsewhere", e);
        }
        return released.size();
    }

    /** What open work names this pass, as {@code type/id}; empty before the first. */
    private java.util.Set<String> needed = java.util.Set.of();

    /** The ids of a type's records open work names, kept whatever the bound. */
    private Object[] neededOf(String typeName) {
        String prefix = typeName + "/";
        return needed.stream().filter(reference -> reference.startsWith(prefix))
                .map(reference -> reference.substring(prefix.length())).toArray();
    }

    /**
     * Each record from state and history, with what is said of it, audited by rule as one entry naming every id
     * the pass removed — written however the pass ends, so a record removed is never one the trail does not name.
     */
    private void remove(Connection c, String typeName, List<String> ids, String rule)
            throws SQLException {
        List<String> removed = new ArrayList<>();
        try {
            removeEach(c, ids, removed);
        } finally {
            auditSink.recordAll("retention-remove", typeName, removed,
                    rule + (atAPlace ? " at a place" : ""));
        }
    }

    private void removeEach(Connection c, List<String> ids, List<String> removed) throws SQLException {
        for (String id : ids) {
            c.setAutoCommit(false);
            try {
                for (String sql : List.of(
                        "DELETE FROM %s_held_elsewhere WHERE object_id = ?::uuid".formatted(Domains.tables(domain)),
                        "DELETE FROM %s_kept_on_the_place WHERE object_id = ?::uuid".formatted(Domains.tables(domain)),
                        "DELETE FROM %s_history WHERE id = ?::uuid".formatted(Domains.historyTables(domain)),
                        "DELETE FROM %s_identifier WHERE object_id = ?::uuid".formatted(Domains.tables(domain)),
                        "DELETE FROM %s_reference WHERE owner_id = ?::uuid".formatted(Domains.tables(domain)),
                        "DELETE FROM %s_data WHERE id = ?::uuid".formatted(Domains.tables(domain)))) {
                    try (PreparedStatement ps = c.prepareStatement(sql)) {
                        ps.setString(1, id);
                        ps.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
            removed.add(id);
        }
    }
}
