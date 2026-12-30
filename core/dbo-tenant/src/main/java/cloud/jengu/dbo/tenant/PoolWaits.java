package cloud.jengu.dbo.tenant;

import cloud.jengu.dbo.telemetry.Label;
import cloud.jengu.dbo.telemetry.Labels;
import cloud.jengu.dbo.telemetry.Telemetry;
import java.time.Duration;

/**
 * How work waited for a connection to one tenant's database, measured under
 * that tenant: how long each wait took, how many wait now, how often a wait
 * ran out, and how long a connection was held.
 *
 * <p>Knows nothing of the pool that calls it, because every bundle that builds
 * a tenant's pool carries a private copy of its pool library: each hands its
 * own pool's hook a {@code PoolWaits}, and the numbers are one vocabulary.
 */
public final class PoolWaits {

    static final String WAIT = "dbo.tenant.connection.wait";
    static final String WAITING = "dbo.tenant.connection.waiting";
    static final String TIMED_OUT = "dbo.tenant.connection.timed-out";
    static final String HELD = "dbo.tenant.connection.held";

    private final Telemetry telemetry;
    private final Labels labels;

    public PoolWaits(String tenant, Telemetry telemetry) {
        this.telemetry = telemetry == null ? Telemetry.none() : telemetry;
        this.labels = Labels.of(Label.TENANT, tenant);
    }

    /** For the node's own telemetry, as installed. */
    public static PoolWaits of(String tenant) {
        return new PoolWaits(tenant, Telemetry.installed());
    }

    /** A connection was handed out after this long, with this many still waiting. */
    public void acquired(long nanos, int stillWaiting) {
        telemetry.observed(WAIT, Duration.ofNanos(nanos), labels);
        telemetry.level(WAITING, stillWaiting, labels);
    }

    /** A wait ran out without a connection. */
    public void timedOut() {
        telemetry.counted(TIMED_OUT, 1, labels);
    }

    /** A connection was given back after being held this long. */
    public void held(long millis) {
        telemetry.observed(HELD, Duration.ofMillis(millis), labels);
    }
}
