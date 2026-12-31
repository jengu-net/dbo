package cloud.jengu.dbo.harness;

import cloud.jengu.dbo.core.api.Domains;
import cloud.jengu.dbo.core.api.TypeRegistration;
import cloud.jengu.dbo.policy.AuditModel;
import cloud.jengu.dbo.postgres.PgObjectStore;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.sync.ContentSyncEngine;
import cloud.jengu.dbo.work.WorkModel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * A tenant's node was replaced while its last long query still read the runs; the new node's schema check asked for
 * a column the table already had, in a way that waits for every reader, and the tenant stayed down 156 s until the
 * old query ended — with every later statement on the table queued behind the check.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ATenantsStartIsNotHeldBySomeoneReadingItsDataIT {

    private PGSimpleDataSource ds;
    private List<TypeRegistration> types;

    @BeforeAll
    void up() {
        ds = new PGSimpleDataSource();
        ds.setUrl(SharedPostgres.urlFor("ATenantsStartIsNotHeldBySomeoneReadingItsDataIT"));
        ds.setUser(SharedPostgres.get().getUsername());
        ds.setPassword(SharedPostgres.get().getPassword());
        types = new ArrayList<>(WorkModel.registrations());
        types.addAll(AuditModel.registrations());
        new PgObjectStore(ds, types); // the store as the replaced node left it
        syncInto(); // and its sync's tables
    }

    @Test
    @DisplayName("a store started again while someone holds a read of its runs comes up at once, not after the reader")
    @Proving(DboPromises.OPS_A_TENANTS_START_IS_NOT_HELD_BY_SOMEONE_READING_ITS_DATA)
    void aStartIsNotHeldBySomeoneReadingTheRuns() throws Exception {
        try (Connection reader = ds.getConnection(); var st = reader.createStatement()) {
            reader.setAutoCommit(false);
            // A read still open, as a replaced node's long query is: it holds the table until it ends.
            st.executeQuery("SELECT count(*) FROM " + Domains.tables(WorkModel.DOMAIN) + "_data").close();
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> new PgObjectStore(ds, types),
                    "the store's start waited for someone reading its runs");
            reader.rollback();
        }
    }

    @Test
    @DisplayName("a sync started again while someone holds a read of what it parked comes up at once, not after the reader")
    @Proving(DboPromises.OPS_A_TENANTS_START_IS_NOT_HELD_BY_SOMEONE_READING_ITS_DATA)
    void aSyncsStartIsNotHeldBySomeoneReadingWhatItParked() throws Exception {
        try (Connection reader = ds.getConnection(); var st = reader.createStatement()) {
            reader.setAutoCommit(false);
            st.executeQuery("SELECT count(*) FROM " + Domains.tables(WorkModel.DOMAIN) + "_sync_shadow").close();
            assertTimeoutPreemptively(Duration.ofSeconds(20), this::syncInto,
                    "the sync's start waited for someone reading what it parked");
            reader.rollback();
        }
    }

    /** A sync into the work domain, as a node builds it at its start: its tables are made or checked then. */
    private void syncInto() {
        new ContentSyncEngine(null, null, null, ds, WorkModel.DOMAIN, "1", List.of());
    }
}
