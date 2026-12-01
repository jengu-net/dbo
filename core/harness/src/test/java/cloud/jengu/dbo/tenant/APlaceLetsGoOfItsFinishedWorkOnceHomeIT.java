package cloud.jengu.dbo.tenant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloud.jengu.dbo.core.api.TypeRegistration;
import cloud.jengu.dbo.core.process.StepDeclaration;
import cloud.jengu.dbo.harness.SharedPostgres;
import cloud.jengu.dbo.postgres.PgObjectStore;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.work.Run;
import cloud.jengu.dbo.work.Runs;
import cloud.jengu.dbo.work.Status;
import cloud.jengu.dbo.work.WorkModel;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * A place keeps every run it performed, and every version of every run, unless it lets go of them: its tenant holds
 * what went home, and the place's copy of finished work grows with what the place does.
 */
@Tag("integration")
class APlaceLetsGoOfItsFinishedWorkOnceHomeIT {

    private static final StepDeclaration WORK =
            StepDeclaration.of("lab.order.fulfil", "1", WorkModel.DOMAIN).taking("order", "ServiceRequest");

    @Test
    @DisplayName("finished work once home and older than the place keeps it is let go with its history; work open, "
            + "not yet home, or part of open work stays")
    @Proving(DboPromises.PROC_A_PLACE_LETS_GO_OF_ITS_FINISHED_WORK_ONCE_HOME)
    void finishedWorkOnceHomeIsLetGo() throws Exception {
        PGSimpleDataSource place = database("place_lets_go");
        List<TypeRegistration> declarations = new ArrayList<>(WorkModel.registrations());
        Runs runs = new Runs(new PgObjectStore(place, declarations));

        Run finished = runs.ended(runs.opening(WORK, "order", "ServiceRequest/1", "Device/ester", null),
                Status.COMPLETED, "Device/ester", "done");
        Run open = runs.opening(WORK, "order", "ServiceRequest/2", "Device/ester", null);
        Run partOfOpen = runs.ended(runs.opening(WORK, "order", "ServiceRequest/3", "Device/ester", open),
                Status.COMPLETED, "Device/ester", "done");
        PlaceRuns places = new PlaceRuns("place", place, runs, Duration.ZERO,
                Clock.fixed(Instant.now().plusSeconds(60), ZoneOffset.UTC));

        assertEquals(0, places.letGo(), "work was let go before it went home");
        assertTrue(held(place, finished.id()), "finished work not yet home is gone");

        // Gone home: nothing of it left on the place's work feed.
        try (Connection c = place.getConnection(); var st = c.createStatement()) {
            st.execute("DELETE FROM state.work_outbox");
        }
        assertTrue(places.letGo() >= 1, "the finished work home was not let go");
        assertTrue(!held(place, finished.id()), "finished work home is still held");
        assertEquals(0, rows(place, "SELECT COUNT(*) FROM history.work_history WHERE id = ?::uuid", finished.id()),
                "its history is still held");
        assertTrue(held(place, open.id()), "open work was let go");
        assertTrue(held(place, partOfOpen.id()), "part of open work was let go while it is open");

        // The work it was part of over and home too: both go.
        runs.ended(runs.byKey(open.key()).orElseThrow(), Status.COMPLETED, "Device/ester", "done");
        try (Connection c = place.getConnection(); var st = c.createStatement()) {
            st.execute("DELETE FROM state.work_outbox");
        }
        assertTrue(places.letGo() >= 2, "the open work, over now, and its part were not let go");
        assertTrue(!held(place, open.id()) && !held(place, partOfOpen.id()),
                "the work over now, or its part, is still held");
    }

    private static boolean held(PGSimpleDataSource db, String id) throws Exception {
        return rows(db, "SELECT COUNT(*) FROM state.work_data WHERE id = ?::uuid", id) > 0;
    }

    private static long rows(PGSimpleDataSource db, String sql, String id) throws Exception {
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, id);
            try (ResultSet row = ps.executeQuery()) {
                row.next();
                return row.getLong(1);
            }
        }
    }

    private static PGSimpleDataSource database(String name) throws Exception {
        String url = SharedPostgres.urlFor("APlaceLetsGoOfItsFinishedWorkOnceHomeIT");
        try (Connection c = DriverManager.getConnection(url, SharedPostgres.get().getUsername(),
                SharedPostgres.get().getPassword()); var st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name);
            st.execute("CREATE DATABASE " + name);
        }
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(url.substring(0, url.lastIndexOf('/') + 1) + name);
        ds.setUser(SharedPostgres.get().getUsername());
        ds.setPassword(SharedPostgres.get().getPassword());
        return ds;
    }
}
