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

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tenant keeps its finished runs a quarter before they leave, and some of its runs have parts that never end. Its
 * hand-off ran hourly and searched its runs again for every day it had already handed off and still kept, each
 * search passing every finished run to ask whether a part of it was open: hours of the database a day, to find
 * nothing new.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HandingOffRunsCostsOnePassARoundIT {

    private static final Instant NOW = Instant.parse("2026-12-18T12:00:00Z");
    private static final int DAYS = 12;

    private PGSimpleDataSource ds;
    private PgObjectStore engine;
    private PolicyObjectStore store;
    private Runs runs;
    private final AtomicInteger asked = new AtomicInteger();

    @TempDir
    Path archives;

    @BeforeAll
    void up() {
        ds = new PGSimpleDataSource();
        ds.setUrl(SharedPostgres.urlFor("HandingOffRunsCostsOnePassARoundIT"));
        ds.setUser(SharedPostgres.get().getUsername());
        ds.setPassword(SharedPostgres.get().getPassword());
        List<TypeRegistration> types = new ArrayList<>(WorkModel.registrations());
        types.addAll(AuditModel.registrations());
        engine = new PgObjectStore(ds, types);
        store = new PolicyObjectStore(engine, new TenantPolicies(TenantPolicies.AuditLevel.WRITES,
                TenantPolicies.Discipline.STANDARD, Map.of(), Map.of()));
        runs = new Runs(engine);
    }

    /** The test's database, counting each statement that reads the runs themselves. */
    private DataSource counting() {
        String runsRead = Domains.tables(WorkModel.DOMAIN) + "_data d";
        return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object out = invoke(ds, method, args);
                    if (!(out instanceof Connection c)) {
                        return out;
                    }
                    return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                            (p, m, a) -> {
                                if (m.getName().equals("prepareStatement") && a != null && a.length > 0
                                        && a[0] instanceof String sql && sql.contains(runsRead)) {
                                    asked.incrementAndGet();
                                }
                                return invoke(c, m, a);
                            });
                });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /** A run as if it had ended this long before the test's now: its row and every version of it. */
    private void endedAgo(Run run, Duration ago) throws Exception {
        try (Connection c = ds.getConnection(); var st = c.createStatement()) {
            String when = "timestamptz '" + NOW.minus(ago) + "'";
            String id = runs.byKey(run.key()).orElseThrow().id();
            st.execute("UPDATE " + Domains.tables(WorkModel.DOMAIN) + "_data SET last_updated = " + when
                    + " WHERE id = '" + id + "'");
            st.execute("UPDATE " + Domains.historyTables(WorkModel.DOMAIN) + "_history SET last_updated = " + when
                    + " WHERE id = '" + id + "'");
        }
    }

    private static LocalDate dayOf(Duration ago) {
        return LocalDate.ofInstant(NOW.minus(ago), ZoneOffset.UTC);
    }

    @Test
    @DisplayName("a round with nothing new reads the runs twice however many days are kept, and a day that became "
            + "due when its open part ended is still handed off")
    @Proving(DboPromises.POL_HANDING_OFF_RUNS_COSTS_ONE_PASS_A_ROUND)
    void aRoundReadsTheRunsOnceHoweverManyDaysAreKept() throws Exception {
        for (int i = 1; i <= DAYS; i++) {
            endedAgo(runs.closed(runs.pipeline("lab.report", "return", "kept-" + i, List.of("r5"))),
                    Duration.ofDays(i + 1));
        }
        Run parent = runs.closed(runs.pipeline("lab.order", "fulfil", "waits-for-its-part", List.of("r5")));
        Run part = runs.item(parent, "Observation/x", Failure.of(new IllegalArgumentException("wrong")),
                "a person decides");
        Duration parentAgo = Duration.ofDays(DAYS + 8);
        endedAgo(parent, parentAgo);
        endedAgo(part, Duration.ofDays(1));
        assertTrue(part.open(), "the part is not open, so this proves less");

        // Kept in the store a quarter: every day is handed off, none let go.
        HandOff handOff = new HandOff(counting(), "acme", new TenantPolicies.AuditArchive(archives.toString(),
                Duration.ofDays(90), null), store, HandOff.Kind.RUNS, Set::of);
        List<LocalDate> handed = new ArrayList<>();
        for (int round = 0; round < 3; round++) {
            handed.addAll(handOff.round(NOW).handedOff());
        }
        assertEquals(DAYS, handed.size(), "not every day of finished runs was handed off: " + handed);
        assertTrue(!handed.contains(dayOf(parentAgo)), "a run whose part is open was handed off");

        asked.set(0);
        HandOff.Round nothingNew = handOff.round(NOW);
        assertTrue(nothingNew.handedOff().isEmpty() && nothingNew.letGo() == 0, "a round found work: " + nothingNew);
        assertEquals(2, asked.get(), "a round with nothing new read the runs " + asked.get() + " times for "
                + DAYS + " days kept: once to hand off and once to let go is what it needs");

        runs.closed(runs.byKey(part.key()).orElseThrow());
        endedAgo(part, Duration.ofDays(1));
        List<LocalDate> late = handOff.round(NOW).handedOff();
        assertTrue(late.contains(dayOf(parentAgo)), "the day of a run whose part ended later was not handed off: "
                + late);
    }
}
