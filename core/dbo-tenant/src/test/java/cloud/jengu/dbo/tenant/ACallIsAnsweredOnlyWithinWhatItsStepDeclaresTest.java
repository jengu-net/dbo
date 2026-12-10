package cloud.jengu.dbo.tenant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.runner.transport.Calls;
import cloud.jengu.dbo.tenant.api.RegisterStanding;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Every call passes the place's membrane before anything answers it (item 039): a step declared answered live, the
 * asker's to take, its purpose agreed, its slots only — and the answer cut to the fields the step declares.
 */
class ACallIsAnsweredOnlyWithinWhatItsStepDeclaresTest {

    private static final String FIND = "lab.subject.find";

    private static final String LAB = """
            {"code":"lab","face":"r5",
             "purposes":{"find-subject":"A person's code finds them in the system the place reaches"},
             "types":[{"name":"Parameters","identity":"internal","handling":"operational"}],
             "steps":[{"code":"lab.subject.find","slots":{"code":"Parameters"},
                       "live":{"answers":["reference","orders"]},"registerPurpose":"find-subject"},
                      {"code":"lab.report.send","slots":{"code":"Parameters"}}]}""";

    private static final Calls.Asker DOCTOR = new Calls.Asker("mari", "Practitioner/mari",
            List.of("user/*.read", "work/lab.*"), List.of("doctor"));

    private final AtomicReference<TenantSpec> declared = new AtomicReference<>(TenantSpec.parse(LAB));
    private final AtomicReference<Set<String>> standing = new AtomicReference<>(Set.of(FIND));
    private final AtomicInteger reached = new AtomicInteger();

    private final CallMembrane membrane = new CallMembrane(declared::get,
            () -> new RegisterStanding.Standing(Map.of(), standing.get(), null, null));

    /** What the place's own system would say: more than the step declares its answer carries. */
    private Calls.Answerer answering(String kind) {
        return membrane.around(new Calls.Answerer() {
            @Override
            public String kind() {
                return kind;
            }

            @Override
            public Map<String, Object> answer(Calls.Asker asker, Map<String, Object> slots) {
                reached.incrementAndGet();
                return Map.of("reference", "Patient/77", "orders", 2, "name", "Mari Maasikas",
                        "code", slots.get("code"));
            }
        });
    }

    @Test
    @DisplayName("a call within its step is answered with the fields the step declares and nothing else")
    @Proving(DboPromises.PROC_A_CALL_IS_ANSWERED_ONLY_WITHIN_WHAT_ITS_STEP_DECLARES)
    void aCallWithinItsStepIsAnsweredWithItsDeclaredFieldsOnly() {
        assertEquals(Map.of("reference", "Patient/77", "orders", 2),
                answering(FIND).answer(DOCTOR, Map.of("code", "38001010000")));
    }

    @Test
    @DisplayName("a kind not answered live, a person who may not take the step, a purpose not agreed and a field "
            + "the step does not take are each refused before anything answers")
    @Proving(DboPromises.PROC_A_CALL_IS_ANSWERED_ONLY_WITHIN_WHAT_ITS_STEP_DECLARES)
    void eachCheckRefusesBeforeAnythingAnswers() {
        assertRefused("is not a step this tenant answers live",
                () -> answering("lab.report.send").answer(DOCTOR, Map.of()));
        assertRefused("may not take",
                () -> answering(FIND).answer(new Calls.Asker("pat", "Practitioner/pat",
                        List.of("user/*.read", "work/lab.report.send"), List.of("nurse")), Map.of()));
        assertRefused("is not asked with 'name'",
                () -> answering(FIND).answer(DOCTOR, Map.of("code", "1", "name", "Mari")));
        standing.set(Set.of());
        assertRefused("the register does not agree",
                () -> answering(FIND).answer(DOCTOR, Map.of("code", "1")));

        assertEquals(0, reached.get(), "something answered a call the membrane refused");
    }

    @Test
    @DisplayName("a step withdrawn from the declaration is refused from its next call, read at the call")
    @Proving(DboPromises.PROC_A_CALL_IS_ANSWERED_ONLY_WITHIN_WHAT_ITS_STEP_DECLARES)
    void aStepWithdrawnIsRefusedAtItsNextCall() {
        Calls.Answerer find = answering(FIND);
        assertEquals(2, find.answer(DOCTOR, Map.of("code", "1")).size());

        declared.set(TenantSpec.parse(LAB.replace("\"live\":{\"answers\":[\"reference\",\"orders\"]},", "")));

        assertRefused("is not a step this tenant answers live", () -> find.answer(DOCTOR, Map.of("code", "1")));
    }

    private static void assertRefused(String said, Runnable call) {
        IllegalStateException refused = assertThrows(IllegalStateException.class, call::run);
        assertTrue(refused.getMessage().contains(said), "refused for something else: " + refused.getMessage());
    }
}
