package cloud.jengu.dbo.stream;

import dev.dbos.transact.DBOSClient;
import dev.dbos.transact.workflow.ListWorkflowsInput;
import dev.dbos.transact.workflow.WorkflowState;
import dev.dbos.transact.workflow.WorkflowStatus;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Lets go of what the durable substrate keeps of work the store finished.
 *
 * <p>The substrate keeps every workflow it ran for good, with every step it
 * recorded, every message sent to it and every event it set, and runs no
 * retention of its own: its collection is reachable only through its admin
 * server and its hosted conductor. So the store deletes the workflows it
 * started that ended — succeeded, failed or cancelled — before a moment, and
 * nothing else. One that is pending, enqueued or delayed is work, and one that
 * ran out of recoveries waits for somebody to resume it.
 *
 * <p>In deletions of a {@link #BATCH} at a time, for no longer than it is
 * given: a substrate a month behind is let go of over several rounds, and no
 * one of them holds it.
 */
public final class FinishedWorkflows {

    /** The most workflows one deletion takes, with everything each recorded. */
    static final int BATCH = 100;

    private static final List<WorkflowState> ENDED =
            List.of(WorkflowState.SUCCESS, WorkflowState.ERROR, WorkflowState.CANCELLED);

    private FinishedWorkflows() {
    }

    /**
     * Deletes the workflows in one schema of a substrate that ended before a
     * moment, whichever of the store's applications started them.
     *
     * @param schema the schema the substrate's tables are in; one that does
     *               not exist yet holds nothing to let go of
     * @return how many were deleted
     */
    public static int letGo(DataSource substrate, String schema, Instant endedBefore,
            Duration budget) {
        if (!exists(substrate, schema)) {
            return 0;
        }
        long until = System.nanoTime() + budget.toNanos();
        int deleted = 0;
        // Named by no application, so it sees every one's: the door, the
        // subscriptions, the scheduler and the fleet each start workflows
        // under a name of their own.
        try (DBOSClient client = new DBOSClient(substrate, schema)) {
            while (System.nanoTime() < until) {
                List<String> ended = client.listWorkflows(new ListWorkflowsInput()
                                .withStatus(ENDED)
                                .withCompletedBefore(endedBefore)
                                .withLimit(BATCH)
                                .withLoadInput(false)
                                .withLoadOutput(false))
                        .stream().map(WorkflowStatus::workflowId).toList();
                if (ended.isEmpty()) {
                    break;
                }
                client.deleteWorkflows(ended, false);
                deleted += ended.size();
                if (ended.size() < BATCH) {
                    break;
                }
            }
        }
        return deleted;
    }

    private static boolean exists(DataSource substrate, String schema) {
        try (Connection c = substrate.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT 1 FROM information_schema.tables "
                             + "WHERE table_schema = ? AND table_name = 'workflow_status'")) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not read whether the substrate has '"
                    + schema + "'", e);
        }
    }
}
