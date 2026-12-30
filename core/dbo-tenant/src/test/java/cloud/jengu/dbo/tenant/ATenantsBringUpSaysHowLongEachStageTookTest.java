package cloud.jengu.dbo.tenant;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * A tenant that took minutes to come up said only its total; which stage held it could not be told afterwards. Each
 * stage's time is kept, in order, so the bring-up says it.
 */
class ATenantsBringUpSaysHowLongEachStageTookTest {

    @Test
    void eachStageIsSaidWithTheTimeSinceTheOneBeforeItInOrder() {
        AtomicLong now = new AtomicLong(1_000);
        BringUpStages stages = new BringUpStages("rh", now::get);

        now.addAndGet(3);
        stages.reached("decided");
        now.addAndGet(370_000);
        stages.reached("working key resolved");
        now.addAndGet(988);
        stages.reached("face");

        assertEquals("decided=3ms working key resolved=370000ms face=988ms", stages.stages());
    }
}
