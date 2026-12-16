package cloud.jengu.dbo.harness;

import cloud.jengu.dbo.core.api.Domains;
import cloud.jengu.dbo.core.api.Criteria;
import cloud.jengu.dbo.core.api.StoredObject;
import cloud.jengu.dbo.policy.AuditHandOff;
import cloud.jengu.dbo.policy.AuditModel;
import cloud.jengu.dbo.policy.PolicyObjectStore;
import cloud.jengu.dbo.policy.TenantPolicies;
import cloud.jengu.dbo.postgres.PgObjectStore;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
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
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A trail kept for good outgrows the store that keeps it: a lab's was most of its database's growth. The store is
 * for the trail that is used; what is kept longer goes out of it as files, and an entry leaves only once it has.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TheTrailLeavesTheStoreOnlyHandedOffIT {

    /** Noon, so yesterday is over and settled. */
    private static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");
    private static final LocalDate TODAY = LocalDate.parse("2026-12-16");

    private PGSimpleDataSource ds;
    private PgObjectStore engine;

    @TempDir
    Path archives;

    @BeforeAll
    void up() {
        ds = new PGSimpleDataSource();
        ds.setUrl(SharedPostgres.urlFor("TheTrailLeavesTheStoreOnlyHandedOffIT"));
        ds.setUser(SharedPostgres.get().getUsername());
        ds.setPassword(SharedPostgres.get().getPassword());
        engine = new PgObjectStore(ds, AuditModel.registrations());
    }

    private PolicyObjectStore store(String folder, Duration keepArchived) {
        return new PolicyObjectStore(engine, new TenantPolicies(TenantPolicies.AuditLevel.WRITES,
                TenantPolicies.Discipline.STANDARD, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                new TenantPolicies.AuditArchive(folder, Duration.ofDays(1), keepArchived)));
    }

    /** Entries of a day, as if written then. */
    private List<String> entries(PolicyObjectStore store, LocalDate day, int n) throws Exception {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ids.add(store.recordCustom("handed.test", "Thing", day + "-" + i, Map.of()));
        }
        try (Connection c = ds.getConnection(); var ps = c.prepareStatement("UPDATE "
                + Domains.tables(AuditModel.DOMAIN) + "_data SET last_updated = ? WHERE id = ANY(?)")) {
            ps.setTimestamp(1, java.sql.Timestamp.from(day.atTime(9, 0).toInstant(ZoneOffset.UTC)));
            ps.setArray(2, c.createArrayOf("uuid", ids.stream().map(java.util.UUID::fromString).toArray()));
            ps.executeUpdate();
        }
        return ids;
    }

    private static List<String> lines(Path file) throws Exception {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new GZIPInputStream(
                Files.newInputStream(file)), StandardCharsets.UTF_8))) {
            return in.lines().toList();
        }
    }

    @Test
    @DisplayName("a day of the trail leaves the store only once handed off to its archive and past the store's "
            + "time; one not handed off, or holding more than its file, stays; the files go after their own time")
    @Proving(DboPromises.POL_THE_TRAIL_LEAVES_THE_STORE_ONLY_HANDED_OFF_TO_ITS_ARCHIVE)
    void theTrailLeavesTheStoreOnlyHandedOff() throws Exception {
        LocalDate threeAgo = TODAY.minusDays(3);
        LocalDate twoAgo = TODAY.minusDays(2);
        LocalDate yesterday = TODAY.minusDays(1);
        // An archive that is not there: a file where its folder would be.
        Path away = archives.resolve("away");
        Files.writeString(away, "not a folder");
        PolicyObjectStore unreachable = store(away.toString(), null);
        List<String> first = entries(unreachable, threeAgo, 5);
        entries(unreachable, twoAgo, 4);
        entries(unreachable, yesterday, 3);
        AuditHandOff nowhere = new AuditHandOff(ds, "acme", unreachable.policies().auditArchive(), unreachable);

        assertThrows(RuntimeException.class, () -> nowhere.round(NOW), "a hand-off to nowhere said nothing");
        assertEquals(0, nowhere.letGo(NOW, 1_000_000, new ArrayList<>()), "entries not handed off were let go");
        assertEquals(5, nowhere.count(threeAgo));

        PolicyObjectStore store = store(archives.resolve("kept").toString(), Duration.ofDays(5));
        AuditHandOff handOff = new AuditHandOff(ds, "acme", store.policies().auditArchive(), store);
        AuditHandOff.Round round = handOff.round(NOW);

        assertEquals(List.of(threeAgo, twoAgo, yesterday), round.handedOff(), "not every day over handed off");
        assertEquals(9, round.letGo(), "not the days past the store's time, handed off, let go");
        assertEquals(0, handOff.count(threeAgo));
        assertEquals(0, handOff.count(twoAgo));
        assertEquals(3, handOff.count(yesterday), "a day within the store's time was let go");
        AuditHandOff.Handed handed = handOff.handed(threeAgo).orElseThrow();
        Path file = handOff.file(threeAgo);
        assertEquals(file.toString(), handed.file());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))),
                handed.sha256(), "the store's digest is not the file's");
        List<String> kept = lines(file);
        assertEquals(5, kept.size());
        assertEquals(5, handed.entries());
        for (String id : first) {
            assertTrue(kept.stream().anyMatch(line -> line.startsWith("{\"id\":\"" + id + "\"")
                    && line.contains("\"entry\":{") && line.contains("handed.test")), "the file lost " + id);
        }
        List<StoredObject> said = engine.select(Criteria.of("AuditEntry").eq("targetId", cloud.jengu.dbo.core.api.EnvelopeValue.of(handed.id())).limit(10));
        assertTrue(said.stream().anyMatch(s -> new String(s.payload(), StandardCharsets.UTF_8)
                .contains("audit-let-go")), "the letting go is not on the trail, naming the hand-off");

        // Yesterday grows after it was handed off: it is held, whatever its time.
        entries(store, yesterday, 1);
        List<LocalDate> heldBack = new ArrayList<>();
        assertEquals(0, handOff.letGo(NOW.plus(Duration.ofDays(3)), 1_000_000, heldBack));
        assertEquals(List.of(yesterday), heldBack);
        assertEquals(4, handOff.count(yesterday), "a day holding more than its file was let go");

        // Files go after their own time, never while the store still holds their day.
        List<LocalDate> expired = handOff.expire(NOW.plus(Duration.ofDays(5)));
        assertEquals(List.of(threeAgo, twoAgo), expired);
        assertFalse(Files.exists(file));
        assertTrue(handOff.handed(threeAgo).orElseThrow().expired(), "the store's account does not say it went");
        assertTrue(Files.exists(handOff.file(yesterday)), "a file went while the store held its day");
    }
}
