package cloud.jengu.dbo.harness;

import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.runner.transport.StreamCarrier;
import cloud.jengu.dbo.stream.FinishedWorkflows;
import cloud.jengu.dbo.stream.SubstrateCarrier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A door opened again and again over one substrate, as a node that restarts
 * opens it, each generation answering an ask before the next replaces it; and
 * then the substrate swept of what finished.
 */
@Tag("integration")
class TheSubstrateLetsGoOfWhatTheStoreFinishedIT {

    private static final String TENANT = "spent";

    @Test
    @DisplayName("a door lets go of the generations it has spent as it opens the next, keeping "
            + "the one before, and is still found; what else finished goes once it is older "
            + "than the substrate keeps it, and what is open stays")
    @Proving(DboPromises.PROC_WHAT_THE_SUBSTRATE_KEEPS_OF_FINISHED_WORK_IS_BOUNDED)
    void theSubstrateLetsGoOfWhatTheStoreFinished() throws Exception {
        PGSimpleDataSource substrate = new PGSimpleDataSource();
        substrate.setUrl(SharedPostgres.urlFor("TheSubstrateLetsGoOfWhatTheStoreFinishedIT"));
        substrate.setUser(SharedPostgres.get().getUsername());
        substrate.setPassword(SharedPostgres.get().getPassword());
        SubstrateCarrier carrier = new SubstrateCarrier(substrate);

        try (StreamCarrier.Asker asker = carrier.asker(TENANT, "participant")) {
            // Four runs of a node, each serving one ask through the generation
            // it opened and stopping without closing it.
            for (int run = 1; run <= 4; run++) {
                StreamCarrier.Door door = carrier.door(TENANT);
                String said = "run " + run;
                door.serve((id, ask) -> said);
                assertEquals(Optional.of(said), asker.ask("ask-" + run, "hello",
                        Duration.ofSeconds(60)), "run " + run + " was not asked through its door");
                door.close();
            }
            assertTrue(recorded(substrate, 4) > 0, "a generation that served an ask recorded "
                    + "nothing, so letting one go proves nothing");

            // The fifth opens over them: it closes the fourth, which a run
            // that is gone left open, and lets go of what came before the one
            // before it.
            try (StreamCarrier.Door fifth = carrier.door(TENANT)) {
                fifth.serve((id, ask) -> "run 5");
                awaitHeld(substrate, List.of(4, 5));
                for (int generation : List.of(1, 2, 3)) {
                    assertEquals(0, recorded(substrate, generation), "generation " + generation
                            + " was let go of, and what it recorded stayed behind");
                }

                // Asked by an end that has spoken to no generation, which
                // looks for the door from the first: it finds the one open.
                try (StreamCarrier.Asker fresh = carrier.asker(TENANT, "another")) {
                    assertEquals(Optional.of("run 5"), fresh.ask("ask-5", "hello",
                            Duration.ofSeconds(60)), "the door was not found once the "
                            + "generations before it were let go of");
                }

                // Nothing finished more recently than the substrate keeps it
                // goes.
                FinishedWorkflows.letGo(substrate, "dbos",
                        Instant.now().minus(Duration.ofHours(1)), Duration.ofSeconds(30));
                assertEquals(List.of(4, 5), held(substrate),
                        "the substrate let go of a generation that finished within the hour");

                // Older than it keeps them, the finished go and the open stays.
                int let = FinishedWorkflows.letGo(substrate, "dbos",
                        Instant.now().plusSeconds(1), Duration.ofSeconds(30));
                assertTrue(let >= 1, "nothing finished was let go");
                assertEquals(List.of(5), held(substrate),
                        "the substrate kept a finished generation, or let go of the open one");
                assertEquals(0, recorded(substrate, 4),
                        "a finished generation was let go of and what it recorded stayed");
                assertEquals(0, finished(substrate),
                        "a finished workflow stayed in the substrate past the sweep");
                assertEquals(Optional.of("run 5"), asker.ask("ask-6", "hello",
                        Duration.ofSeconds(60)), "the open door stopped answering once the "
                        + "substrate was swept");
            }
        }
    }

    /** The generations of the tenant's door the substrate holds, in order. */
    private static List<Integer> held(PGSimpleDataSource substrate) throws Exception {
        List<Integer> held = new ArrayList<>();
        try (Connection c = substrate.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT workflow_uuid FROM dbos.workflow_status WHERE workflow_uuid LIKE ?")) {
            ps.setString(1, SubstrateCarrier.workflowId(TENANT, 0).replaceFirst("0$", "") + "%");
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String id = rs.getString(1);
                    held.add(Integer.parseInt(id.substring(id.lastIndexOf('-') + 1)));
                }
            }
        }
        held.sort(null);
        return held;
    }

    /** What one generation recorded beside its status: steps, messages, events. */
    private static int recorded(PGSimpleDataSource substrate, int generation) throws Exception {
        String id = SubstrateCarrier.workflowId(TENANT, generation);
        int rows = 0;
        try (Connection c = substrate.getConnection()) {
            for (String sql : List.of(
                    "SELECT count(*) FROM dbos.operation_outputs WHERE workflow_uuid = ?",
                    "SELECT count(*) FROM dbos.notifications WHERE destination_uuid = ?",
                    "SELECT count(*) FROM dbos.workflow_events WHERE workflow_uuid = ?")) {
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        rows += rs.getInt(1);
                    }
                }
            }
        }
        return rows;
    }

    /** How many workflows the substrate holds that ended. */
    private static int finished(PGSimpleDataSource substrate) throws Exception {
        try (Connection c = substrate.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM dbos.workflow_status "
                     + "WHERE status IN ('SUCCESS', 'ERROR', 'CANCELLED')");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    /** Waits until the substrate holds exactly these generations of the door. */
    private static void awaitHeld(PGSimpleDataSource substrate, List<Integer> generations)
            throws Exception {
        long giveUp = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        List<Integer> held = held(substrate);
        while (!held.equals(generations) && System.nanoTime() < giveUp) {
            Thread.sleep(200);
            held = held(substrate);
        }
        assertEquals(generations, held, "the door did not let go of the generations it spent");
    }
}
