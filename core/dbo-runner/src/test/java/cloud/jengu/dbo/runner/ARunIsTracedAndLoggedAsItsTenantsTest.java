package cloud.jengu.dbo.runner;

import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.telemetry.Label;
import cloud.jengu.dbo.telemetry.Labels;
import cloud.jengu.dbo.telemetry.Span;
import cloud.jengu.dbo.telemetry.Telemetry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run is one span under the tenant whose work it was, and what the step logs while it performs names that tenant
 * and step without the step having to.
 */
class ARunIsTracedAndLoggedAsItsTenantsTest {

    private static final String STEP = "lab.result.verify";

    static final class Keeping implements Telemetry {
        final List<Span> ended = new CopyOnWriteArrayList<>();

        @Override
        public void counted(String name, long delta, Labels labels) {
        }

        @Override
        public void observed(String name, Duration took, Labels labels) {
        }

        @Override
        public void level(String name, long value, Labels labels) {
        }

        @Override
        public void ended(Span span) {
            ended.add(span);
        }
    }

    @Test
    @DisplayName("a step's work is logged under its tenant and step while it performs, and the "
            + "thread names neither once it is done")
    @Proving(DboPromises.OPS_A_TENANTS_WORK_IS_LOGGED_AS_ITS_OWN)
    void theStepsLinesNameItsTenant() {
        ProvingLane lane = ProvingLane.offering(STEP).lane();
        String[] seen = new String[2];
        new StepRunner(Duration.ofMinutes(5), Duration.ofMillis(1), Telemetry.none())
                .register(StepService.performing(STEP, work -> {
                    seen[0] = MDC.get(TenantLogContext.TENANT);
                    seen[1] = MDC.get(TenantLogContext.STEP);
                    return Outcome.done(Map.of());
                }))
                .attach(lane)
                .cycle();

        assertEquals(lane.tenant(), seen[0]);
        assertEquals(STEP, seen[1]);
        assertNull(MDC.get(TenantLogContext.TENANT), "the tenant outlived its work on the thread");
        assertNull(MDC.get(TenantLogContext.STEP));
    }

    @Test
    @DisplayName("a run is one span labelled with its tenant and step and how it ended, a run "
            + "released marked as failed")
    @Proving(DboPromises.OPS_WORK_LEAVES_THE_NODE_AS_TRACES)
    void aRunIsASpan() {
        Keeping keeping = new Keeping();
        ProvingLane closing = ProvingLane.offering(STEP).lane();
        new StepRunner(Duration.ofMinutes(5), Duration.ofMillis(1), keeping)
                .register(StepService.performing(STEP, work -> Outcome.done(Map.of())))
                .attach(closing)
                .cycle();
        ProvingLane failing = ProvingLane.offering(STEP).lane();
        new StepRunner(Duration.ofMinutes(5), Duration.ofMillis(1), keeping)
                .register(StepService.performing(STEP, work -> Outcome.failed("no answer")))
                .attach(failing)
                .cycle();

        assertEquals(2, keeping.ended.size(), keeping.ended.toString());
        Span closed = keeping.ended.get(0);
        assertEquals("dbo.run", closed.name());
        assertEquals(closing.tenant(), closed.labels().asMap().get(Label.TENANT));
        String step = closed.labels().asMap().get(Label.STEP);
        assertTrue(step != null && STEP.endsWith(step), "labelled as the run's step: " + step);
        assertEquals("closed", closed.labels().asMap().get(Label.OUTCOME));
        assertFalse(closed.isFailed());
        Span released = keeping.ended.get(1);
        assertEquals("released", released.labels().asMap().get(Label.OUTCOME));
        assertTrue(released.isFailed());
        assertFalse(released.labels().asMap().containsValue("no answer"),
                "the step's own words stay on the run");
    }
}
