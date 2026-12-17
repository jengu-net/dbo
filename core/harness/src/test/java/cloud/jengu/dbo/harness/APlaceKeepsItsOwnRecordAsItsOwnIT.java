package cloud.jengu.dbo.harness;

import cloud.jengu.dbo.core.api.Caller;
import cloud.jengu.dbo.core.api.Domains;
import cloud.jengu.dbo.core.api.Handling;
import cloud.jengu.dbo.core.api.HandlingRefusedException;
import cloud.jengu.dbo.core.api.PutRequest;
import cloud.jengu.dbo.core.api.PutResult;
import cloud.jengu.dbo.core.api.TypeRegistration;
import cloud.jengu.dbo.postgres.PgChangeFeed;
import cloud.jengu.dbo.postgres.PgObjectStore;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.sync.ContentDependency;
import cloud.jengu.dbo.sync.ContentSyncEngine;
import cloud.jengu.dbo.testmodel.GadgetModel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.postgresql.ds.PGSimpleDataSource;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A place's record, handed home and sent down again by its tenant, came back as the tenant's copy: read-only on the
 * place that wrote it, so the place's next change to its own record was refused — a lab's waiting result could no
 * longer say it was refused, or taken, and its work went round for weeks. The place keeps its own record as its own.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class APlaceKeepsItsOwnRecordAsItsOwnIT {

    private PGSimpleDataSource tenantDs;
    private PGSimpleDataSource placeDs;
    private PgObjectStore tenant;
    private PgObjectStore place;
    private ContentSyncEngine down;

    @BeforeAll
    void up() throws Exception {
        String url = SharedPostgres.urlFor("APlaceKeepsItsOwnRecordAsItsOwnIT");
        try (Connection c = DriverManager.getConnection(url, SharedPostgres.get().getUsername(),
                SharedPostgres.get().getPassword()); var st = c.createStatement()) {
            st.execute("CREATE DATABASE own_tenant");
            st.execute("CREATE DATABASE own_place");
        }
        String base = url.substring(0, url.lastIndexOf('/') + 1);
        tenantDs = ds(base + "own_tenant");
        placeDs = ds(base + "own_place");
        tenant = new PgObjectStore(tenantDs, GadgetModel.registrations());
        place = new PgObjectStore(placeDs, Registrations.withRuns(GadgetModel.registrations()));
        TypeRegistration gadget = GadgetModel.registrations().getFirst();
        down = new ContentSyncEngine(new ContentDependency("tenant", Set.of("Gadget")),
                new PgChangeFeed(tenantDs, GadgetModel.DOMAIN), place, placeDs, GadgetModel.DOMAIN,
                gadget.payloadVersion(), List.of()).fromItsTenantToAPlace();
    }

    private static PGSimpleDataSource ds(String url) {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(url);
        ds.setUser(SharedPostgres.get().getUsername());
        ds.setPassword(SharedPostgres.get().getPassword());
        return ds;
    }

    private static byte[] gadget(String serial, String name) {
        return ("{\"serial\":\"" + serial + "\",\"vendor\":\"acme\",\"name\":\"" + name + "\",\"weightGrams\":1}")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** A record the place's own run writes, and the tenant holds as handed home under the same id. */
    private PutResult madeOnThePlaceAndHandedHome(String serial) {
        PutResult made;
        try (Caller.InRun run = Caller.writingFor("lab.report.return/change/" + serial)) {
            made = place.put(PutRequest.create("Gadget", gadget(serial, "waiting")));
        }
        tenant.transact(List.of(new PutRequest("Gadget", made.id(), null, gadget(serial, "waiting"))),
                Handling.Authority.SOURCE_TENANT);
        return made;
    }

    private boolean notedAsTheTenants(String id) throws Exception {
        try (Connection c = placeDs.getConnection(); var ps = c.prepareStatement("SELECT 1 FROM "
                + Domains.tables(GadgetModel.DOMAIN) + "_sync_origin WHERE object_id = ?::uuid")) {
            ps.setString(1, id);
            return ps.executeQuery().next();
        }
    }

    @Test
    @DisplayName("a place's own record sent down by its tenant stays the place's own, changeable there; one sent "
            + "back before is its own again; the tenant's own copies keep their origin")
    @Proving(DboPromises.SYNC_A_PLACE_IS_NEVER_SENT_BACK_ITS_OWN_RECORD)
    void aPlaceKeepsItsOwnRecordAsItsOwn() throws Exception {
        PutResult own = madeOnThePlaceAndHandedHome("w-1");
        PutResult theTenants = tenant.put(PutRequest.create("Gadget", gadget("t-1", "the tenant's")));

        down.syncOnce(100);

        assertTrue(!notedAsTheTenants(own.id()), "the place's own record was taken as the tenant's copy");
        assertTrue(notedAsTheTenants(theTenants.id()), "the tenant's own record did not arrive as its copy");
        try (Caller.InRun run = Caller.writingFor("lab.report.return/waiting/w-1")) {
            assertDoesNotThrow(() -> place.put(new PutRequest("Gadget", own.id(), 1L, gadget("w-1", "refused"))),
                    "the place could not change its own record");
        }

        // An echo an older release took in: the place's own record noted as the tenant's copy — and nothing more
        // to come down, as a tenant that now leaves the place's own out of its feed sends nothing of it.
        PutResult echoed;
        try (Caller.InRun run = Caller.writingFor("lab.report.return/change/w-2")) {
            echoed = place.put(PutRequest.create("Gadget", gadget("w-2", "waiting")));
        }
        try (Connection c = placeDs.getConnection(); var ps = c.prepareStatement("INSERT INTO "
                + Domains.tables(GadgetModel.DOMAIN) + "_sync_origin (object_id, dependency, type, source_version_id, "
                + "applied_payload_version, synced_at) VALUES (?::uuid, 'tenant', 'Gadget', 1, NULL, now())")) {
            ps.setString(1, echoed.id());
            ps.executeUpdate();
        }
        assertThrows(HandlingRefusedException.class,
                () -> place.put(new PutRequest("Gadget", echoed.id(), 1L, gadget("w-2", "refused"))),
                "the echo was not read-only, so this proves nothing");

        // The place comes up on a release that knows: its stream, with nothing new to read, repairs the echo.
        ContentSyncEngine restarted = new ContentSyncEngine(new ContentDependency("tenant", Set.of("Gadget")),
                new PgChangeFeed(tenantDs, GadgetModel.DOMAIN), place, placeDs, GadgetModel.DOMAIN,
                GadgetModel.registrations().getFirst().payloadVersion(), List.of()).fromItsTenantToAPlace();
        assertEquals(0, restarted.syncOnce(100), "the stream had something to read; this proves nothing");

        assertTrue(!notedAsTheTenants(echoed.id()));
        assertTrue(notedAsTheTenants(theTenants.id()), "a copy that is the tenant's lost its origin");
        try (Caller.InRun run = Caller.writingFor("lab.report.return/waiting/w-2")) {
            assertDoesNotThrow(() -> place.put(new PutRequest("Gadget", echoed.id(), 1L, gadget("w-2", "refused"))),
                    "the place's record was not its own again");
        }
    }

    @Test
    @DisplayName("an echo an older release wrote over a place's own record is repaired: its own again, and the "
            + "version the stream wrote held by the tenant, not kept as the place's alone for good")
    @Proving(DboPromises.SYNC_A_PLACE_IS_NEVER_SENT_BACK_ITS_OWN_RECORD)
    void anEchoIsRepairedAndWhatCameBackIsHeldByTheTenant() throws Exception {
        PutResult own = madeOnThePlaceAndHandedHome("w-3");
        String gadget = GadgetModel.registrations().getFirst().payloadVersion();
        // An older release: no guard on its stream, which writes the tenant's copy over the place's own record.
        new ContentSyncEngine(new ContentDependency("tenant", Set.of("Gadget")),
                new PgChangeFeed(tenantDs, GadgetModel.DOMAIN), place, placeDs, GadgetModel.DOMAIN, gadget,
                List.of(), "older-release").withRuns(new cloud.jengu.dbo.work.Runs(place)).syncOnce(100);
        long echoed = place.get("Gadget", own.id()).orElseThrow().versionId();
        assertTrue(echoed > 1, "no echo was written, so this proves nothing");
        assertTrue(notedAsTheTenants(own.id()), "the echo was not noted as the tenant's, so this proves nothing");

        new ContentSyncEngine(new ContentDependency("tenant", Set.of("Gadget")),
                new PgChangeFeed(tenantDs, GadgetModel.DOMAIN), place, placeDs, GadgetModel.DOMAIN, gadget,
                List.of(), "this-release").withRuns(new cloud.jengu.dbo.work.Runs(place)).fromItsTenantToAPlace()
                .syncOnce(100);

        assertTrue(!notedAsTheTenants(own.id()), "the place's record is not its own again");
        try (Connection c = placeDs.getConnection(); var ps = c.prepareStatement("SELECT max(version_id) FROM "
                + Domains.tables(GadgetModel.DOMAIN) + "_held_elsewhere WHERE object_id = ?::uuid")) {
            ps.setString(1, own.id());
            var rs = ps.executeQuery();
            assertTrue(rs.next());
            assertEquals(echoed, rs.getLong(1), "the version that came back is not held by the tenant");
        }
    }
}
