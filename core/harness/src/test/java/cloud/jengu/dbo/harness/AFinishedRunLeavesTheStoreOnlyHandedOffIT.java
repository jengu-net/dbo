package cloud.jengu.dbo.harness;

import cloud.jengu.dbo.core.api.Domains;
import cloud.jengu.dbo.core.api.TypeRegistration;
import cloud.jengu.dbo.policy.AuditModel;
import cloud.jengu.dbo.policy.HandOff;
import cloud.jengu.dbo.policy.PolicyObjectStore;
import cloud.jengu.dbo.policy.TenantPolicies;
import cloud.jengu.dbo.postgres.PgObjectStore;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.work.Failure;
import cloud.jengu.dbo.work.Run;
import cloud.jengu.dbo.work.Runs;
import cloud.jengu.dbo.work.WorkModel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tenant kept every run for good — a lab's copies of its edge's runs, 170,000 in two months, each with its
 * versions. A finished run is kept in the store a while and handed to the tenant's archive, as its trail is; one
 * still open, one open work names, or one whose part is still open stays.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AFinishedRunLeavesTheStoreOnlyHandedOffIT {

    private static final Instant NOW = Instant.parse("2026-12-18T12:00:00Z");

    private PGSimpleDataSource ds;
    private PgObjectStore engine;
    private PolicyObjectStore store;
    private Runs runs;

    @TempDir
    Path archives;

    @BeforeAll
    void up() {
        ds = new PGSimpleDataSource();
        ds.setUrl(SharedPostgres.urlFor("AFinishedRunLeavesTheStoreOnlyHandedOffIT"));
        ds.setUser(SharedPostgres.get().getUsername());
        ds.setPassword(SharedPostgres.get().getPassword());
        List<TypeRegistration> types = new ArrayList<>(WorkModel.registrations());
        types.addAll(AuditModel.registrations());
        engine = new PgObjectStore(ds, types);
        store = new PolicyObjectStore(engine, new TenantPolicies(TenantPolicies.AuditLevel.WRITES,
                TenantPolicies.Discipline.STANDARD, Map.of(), Map.of()));
        runs = new Runs(engine);
    }

    /** A run as if it had ended this long ago: its row and every version of it. */
    private void endedAgo(Run run, Duration ago) throws Exception {
        try (Connection c = ds.getConnection(); var st = c.createStatement()) {
            // From the test's own now, as the round asked is: from the
            // database's, the run ended within the window once the calendar
            // passed the day the test was written.
            String when = "timestamptz '" + NOW.minus(ago) + "'";
            String id = runs.byKey(run.key()).orElseThrow().id();
            st.execute("UPDATE " + Domains.tables(WorkModel.DOMAIN) + "_data SET last_updated = " + when
                    + " WHERE id = '" + id + "'");
            st.execute("UPDATE " + Domains.historyTables(WorkModel.DOMAIN) + "_history SET last_updated = " + when
                    + " WHERE id = '" + id + "'");
        }
    }

    @Test
    @DisplayName("a finished run past the store's time leaves only handed off, every version in its file; one open, "
            + "one open work names and one whose part is open stay")
    @Proving(DboPromises.POL_A_FINISHED_RUN_LEAVES_THE_STORE_ONLY_HANDED_OFF_TO_ITS_ARCHIVE)
    void aFinishedRunLeavesTheStoreOnlyHandedOff() throws Exception {
        Run finished = runs.closed(runs.pipeline("lab.report", "return", "finished-1", List.of("r5")));
        Run open = runs.pipeline("lab.report", "return", "open-1", List.of("r5"));
        Run withAnOpenPart = runs.closed(runs.pipeline("lab.order", "fulfil", "parent-1", List.of("r5")));
        Run part = runs.item(withAnOpenPart, "Observation/x", Failure.of(new IllegalArgumentException("wrong")),
                "a person decides");
        Run named = runs.closed(runs.pipeline("lab.report", "release", "named-1", List.of("r5")));
        assertTrue(!finished.open() && open.open() && part.open() && !named.open(),
                "the runs are not as this test needs them");
        for (Run run : List.of(finished, open, withAnOpenPart, part, named)) {
            endedAgo(run, Duration.ofDays(100));
        }
        long versions = engine.history(WorkModel.TYPE, runs.byKey("finished-1").orElseThrow().id()).size();
        assertTrue(versions > 1, "the finished run went through one version, so this proves less");

        String namedId = runs.byKey("named-1").orElseThrow().id();
        HandOff handOff = new HandOff(ds, "acme", new TenantPolicies.AuditArchive(archives.toString(),
                Duration.ofDays(90), null), store, HandOff.Kind.RUNS, () -> Set.of("Run/" + namedId));
        HandOff.Round round = handOff.round(NOW);

        assertEquals(1, round.letGo(), "not the finished run alone let go: " + round);
        assertTrue(runs.byKey("finished-1").isEmpty(), "the finished run stayed");
        assertTrue(runs.byKey("open-1").isPresent(), "an open run was let go");
        assertTrue(runs.byKey("parent-1").isPresent(), "a run whose part is open was let go");
        assertTrue(runs.byKey(part.key()).isPresent(), "an open part was let go");
        assertTrue(runs.byKey("named-1").isPresent(), "a run open work names was let go");

        java.time.LocalDate day = round.handedOff().getFirst();
        Path file = handOff.file(day);
        List<String> lines;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new GZIPInputStream(
                Files.newInputStream(file)), StandardCharsets.UTF_8))) {
            lines = in.lines().toList();
        }
        assertTrue(file.getFileName().toString().startsWith("acme-runs-"), file.toString());
        assertEquals(versions, lines.stream().filter(l -> l.contains("finished-1")).count(),
                "the file does not hold every version of the run it let go");
        assertTrue(lines.stream().noneMatch(l -> l.contains("open-1") || l.contains("parent-1")
                || l.contains("named-1")), "a run that stays was written as if it left");
    }
}
