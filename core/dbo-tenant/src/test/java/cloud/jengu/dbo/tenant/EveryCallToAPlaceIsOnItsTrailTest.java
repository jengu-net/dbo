package cloud.jengu.dbo.tenant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cloud.jengu.dbo.core.api.Caller;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.rest.AuditProjection;
import cloud.jengu.dbo.runner.transport.Call;
import cloud.jengu.dbo.runner.transport.Calls;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Every call to a place goes on the place's trail (decision 014), as the person who asked, saying what happened and
 * never what was asked or answered.
 */
class EveryCallToAPlaceIsOnItsTrailTest {

    /** One entry as the recorder was handed it, with who the machinery would stamp. */
    private record Entry(String code, String who, Map<String, String> detail) {}

    private final List<Entry> recorded = new ArrayList<>();
    private final CallTrail trail = new CallTrail(() -> (code, targetType, targetId, detail) -> {
        recorded.add(new Entry(code, Caller.current(), detail));
        return "entry-" + recorded.size();
    });

    private static final Call FIND = new Call("k1", "lab.subject.find", Map.of("code", "38001010000"), "token");
    private static final Calls.Asker MARI = new Calls.Asker("mari", "Practitioner/mari", List.of(),
            List.of("internal-medicine.doctor"));

    @Test
    @DisplayName("an answered call is on the trail as the person who asked, with whom it was about by the answering "
            + "system's reference and how many matched, and nothing that was asked or answered")
    @Proving(DboPromises.SYNC_EVERY_CALL_TO_A_PLACE_IS_ON_ITS_TRAIL)
    void anAnsweredCallIsOnTheTrailAsWhoAsked() {
        trail.ended(FIND, Optional.of(MARI), Calls.Ended.ANSWERED, null,
                new Calls.Answer(Map.of("name", "Mari Maasikas", "orders", 2), "PID-77", 1));

        Entry entry = recorded.getFirst();
        assertEquals(CallTrail.CODE, entry.code());
        assertEquals("Practitioner/mari", entry.who());
        assertEquals(Map.of("kind", "lab.subject.find", "outcome", "answered", "roles", "internal-medicine.doctor",
                "matched", "1", "subject", "PID-77"), entry.detail());
        assertFalse(entry.detail().values().stream().anyMatch(v -> v.contains("38001010000")
                || v.contains("Maasikas")), "what was asked or answered went on the trail");
        assertEquals("system", Caller.current(), "the asker stayed on the line's thread");
    }

    @Test
    @DisplayName("a refused call is on the trail with why, and one whose asker could not be checked names nobody")
    @Proving(DboPromises.SYNC_EVERY_CALL_TO_A_PLACE_IS_ON_ITS_TRAIL)
    void aRefusedCallIsOnTheTrailWithWhy() {
        trail.ended(FIND, Optional.of(MARI), Calls.Ended.REFUSED, "the register does not agree", null);
        trail.ended(FIND, Optional.empty(), Calls.Ended.REFUSED, "this place could not check who asked", null);

        assertEquals(Map.of("kind", "lab.subject.find", "outcome", "refused", "roles", "internal-medicine.doctor",
                "reason", "the register does not agree"), recorded.get(0).detail());
        assertEquals(CallTrail.UNCHECKED, recorded.get(1).who());
        assertEquals("refused", recorded.get(1).detail().get("outcome"));
    }

    @Test
    @DisplayName("a place keeping no trail does not record a call, so the call is not answered")
    @Proving(DboPromises.SYNC_EVERY_CALL_TO_A_PLACE_IS_ON_ITS_TRAIL)
    void aPlaceWithoutATrailRecordsNothing() {
        CallTrail none = new CallTrail(() -> (AuditProjection.Recorder) null);

        assertThrows(IllegalStateException.class,
                () -> none.ended(FIND, Optional.of(MARI), Calls.Ended.ANSWERED, null, new Calls.Answer(null, null, null)));
    }
}
