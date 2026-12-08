package cloud.jengu.dbo.fhir.element;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import org.junit.jupiter.api.Test;

/**
 * A node brings up every tenant it holds when it starts, and each derives its view from the face's shared
 * definitions and resolves its own profiles against them. Built at the same moment, sixteen at a time, they once
 * failed a few in every hundred: a definition shared by the face carried a marker twice, or one tenant's view
 * emptied the folder another's was opening.
 */
class TenantsComingUpTogetherEachResolveTheirProfilesTest {

    private static final int TOGETHER = 16;
    private static final int ROUNDS = 40;

    @Test
    @Proving(DboPromises.VER_TENANTS_COMING_UP_TOGETHER_EACH_RESOLVE_THEIR_PROFILES)
    void tenantsComingUpAtTheSameMomentEachResolveTheirProfileAndTheFaceStillResolvesOneAfter() throws Exception {
        ElementVersion face = ElementVersion.of("r5");
        List<String> profiles = List.of(ElementRecordProjection.runTaskProfile());
        ConcurrentLinkedQueue<String> refused = new ConcurrentLinkedQueue<>();

        for (int round = 0; round < ROUNDS; round++) {
            CyclicBarrier atOnce = new CyclicBarrier(TOGETHER);
            List<Thread> tenants = new ArrayList<>();
            for (int i = 0; i < TOGETHER; i++) {
                tenants.add(Thread.ofPlatform().start(() -> {
                    try {
                        atOnce.await();
                        face.payloadsFor(Terms.NONE, profiles);
                    } catch (Throwable e) {
                        refused.add(e.toString());
                    }
                }));
            }
            for (Thread tenant : tenants) {
                tenant.join();
            }
        }

        assertEquals(List.of(), refused.stream().distinct().limit(3).toList(),
                refused.size() + " of " + TOGETHER * ROUNDS + " tenants were refused");
        face.payloadsFor(Terms.NONE, profiles);
    }
}
