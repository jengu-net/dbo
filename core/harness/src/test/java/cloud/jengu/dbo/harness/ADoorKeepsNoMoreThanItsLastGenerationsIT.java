package cloud.jengu.dbo.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.runner.transport.StreamCarrier;
import cloud.jengu.dbo.stream.SubstrateCarrier;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * A door that serves long rotates through many generations. The substrate keeps a finished workflow, every step it
 * recorded, every message and every event for good, and runs no retention of its own: the door lets go of its own.
 */
@Tag("integration")
class ADoorKeepsNoMoreThanItsLastGenerationsIT {

    private static final String TENANT = "many-generations";

    @Test
    @DisplayName("a door rotating through many generations keeps the open one and the one before, the rest deleted "
            + "with all they recorded, and one started again continues from the newest")
    @Proving(DboPromises.PROC_A_DOOR_KEEPS_NO_MORE_THAN_ITS_LAST_GENERATIONS)
    void aDoorKeepsNoMoreThanItsLastGenerations() throws Exception {
        PGSimpleDataSource substrate = new PGSimpleDataSource();
        substrate.setUrl(SharedPostgres.urlFor("ADoorKeepsNoMoreThanItsLastGenerationsIT_substrate"));
        substrate.setUser(SharedPostgres.get().getUsername());
        substrate.setPassword(SharedPostgres.get().getPassword());
        // Two asks a generation: twelve asks rotate it six times.
        SubstrateCarrier carrier = new SubstrateCarrier(substrate, 2, 1_000);

        try (StreamCarrier.Door door = carrier.door(TENANT);
                StreamCarrier.Asker asker = carrier.asker(TENANT, "participant")) {
            door.serve((id, ask) -> "answered " + ask);
            for (int i = 1; i <= 12; i++) {
                Optional<String> answer = asker.ask("ask-" + i, "q" + i, Duration.ofSeconds(60));
                assertEquals(Optional.of("answered q" + i), answer, "ask " + i + " was not answered");
            }
            awaitAtMost(substrate, 2, Duration.ofSeconds(30));
        }

        List<Integer> held = generations(substrate);
        assertTrue(held.size() <= 2, "more generations kept than the open one and the one before: " + held);
        assertTrue(held.getLast() >= 6, "the door did not rotate as asked: " + held);
        assertEquals(0, rows(substrate, "SELECT COUNT(*) FROM dbos.operation_outputs WHERE workflow_uuid LIKE ? AND "
                + "workflow_uuid NOT IN (SELECT workflow_uuid FROM dbos.workflow_status)",
                SubstrateCarrier.workflowId(TENANT, 0).replace("-0", "-%")), "steps of a deleted generation are left");

        // Started again over the same substrate: it continues from the newest, not from the first.
        int newest = held.getLast();
        try (StreamCarrier.Door again = carrier.door(TENANT);
                StreamCarrier.Asker asker = carrier.asker(TENANT, "participant")) {
            again.serve((id, ask) -> "again " + ask);
            assertEquals(Optional.of("again q13"), asker.ask("ask-13", "q13", Duration.ofSeconds(60)),
                    "the door started again did not answer");
        }
        assertTrue(generations(substrate).getLast() > newest, "the door started again reused a generation's number: "
                + generations(substrate));
    }

    /** The tenant's door generations the substrate holds, by number. */
    private static List<Integer> generations(PGSimpleDataSource substrate) throws Exception {
        String prefix = SubstrateCarrier.workflowId(TENANT, 0);
        prefix = prefix.substring(0, prefix.length() - 1);
        List<Integer> held = new ArrayList<>();
        try (Connection c = substrate.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT workflow_uuid FROM dbos.workflow_status WHERE workflow_uuid LIKE ?")) {
            ps.setString(1, prefix + "%");
            try (ResultSet row = ps.executeQuery()) {
                while (row.next()) {
                    held.add(Integer.parseInt(row.getString(1).substring(prefix.length())));
                }
            }
        }
        held.sort(null);
        return held;
    }

    private static long rows(PGSimpleDataSource substrate, String sql, String like) throws Exception {
        try (Connection c = substrate.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, like);
            try (ResultSet row = ps.executeQuery()) {
                row.next();
                return row.getLong(1);
            }
        }
    }

    /** Waits until no more than so many generations are held: the letting go runs beside the door. */
    private static void awaitAtMost(PGSimpleDataSource substrate, int most, Duration patience) throws Exception {
        long giveUp = System.nanoTime() + patience.toNanos();
        while (System.nanoTime() < giveUp && generations(substrate).size() > most) {
            Thread.sleep(250);
        }
    }
}
