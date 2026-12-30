package cloud.jengu.dbo.tenant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.telemetry.Label;
import cloud.jengu.dbo.telemetry.Labels;
import cloud.jengu.dbo.telemetry.Span;
import cloud.jengu.dbo.telemetry.Telemetry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A tenant that took minutes to come up said only its total; which stage held it could not be told afterwards. Each
 * stage's time is kept, in order, and the bring-up is one trace under the tenant with a part per stage.
 */
class ATenantsBringUpSaysHowLongEachStageTookTest {

    /** Keeps the spans that end. */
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
    @DisplayName("each stage is said with the time since the one before it, in order")
    @Proving(DboPromises.OPS_A_TENANTS_BRING_UP_SAYS_ITS_STAGES)
    void eachStageIsSaidWithTheTimeSinceTheOneBeforeItInOrder() {
        AtomicLong now = new AtomicLong(1_000);
        BringUpStages stages = new BringUpStages("rh", Telemetry.none(), now::get);

        now.addAndGet(3);
        stages.reached("decided");
        now.addAndGet(370_000);
        stages.reached("working key resolved");
        now.addAndGet(988);
        stages.reached("face");
        stages.said();

        assertEquals("decided=3ms working key resolved=370000ms face=988ms", stages.stages());
    }

    @Test
    @DisplayName("the bring-up is one span under the tenant, each stage a part of it named by its stage, "
            + "and one that threw ends as failed")
    @Proving(DboPromises.OPS_A_TENANTS_BRING_UP_SAYS_ITS_STAGES)
    void theBringUpIsOneTraceWithAPartPerStage() {
        Keeping keeping = new Keeping();
        BringUpStages stages = new BringUpStages("rh", keeping);
        stages.reached("provisioned");
        stages.reached("working key resolved");
        stages.said();

        assertEquals(3, keeping.ended.size(), keeping.ended.toString());
        Span bringUp = keeping.ended.get(2);
        assertEquals(BringUpStages.SPAN, bringUp.name());
        assertEquals("rh", bringUp.labels().asMap().get(Label.TENANT));
        assertEquals("up", bringUp.labels().asMap().get(Label.OUTCOME));
        for (Span stage : keeping.ended.subList(0, 2)) {
            assertEquals(BringUpStages.STAGE, stage.name());
            assertEquals(bringUp.spanId(), stage.parentId());
            assertEquals("rh", stage.labels().asMap().get(Label.TENANT));
        }
        assertEquals("provisioned", keeping.ended.get(0).labels().asMap().get(Label.STAGE));
        assertEquals("working key resolved", keeping.ended.get(1).labels().asMap().get(Label.STAGE));

        Keeping failing = new Keeping();
        BringUpStages broken = new BringUpStages("rh", failing);
        broken.reached("provisioned");
        broken.failed();
        assertTrue(failing.ended.get(1).isFailed(), "a bring-up that threw ends as failed");
    }
}
