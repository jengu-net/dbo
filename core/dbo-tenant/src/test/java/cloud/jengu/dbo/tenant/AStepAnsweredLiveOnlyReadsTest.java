package cloud.jengu.dbo.tenant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A call a person asks of a place is a step the tenant declares answered live (decision 014): it names what its answer
 * carries, is asked through its slots, and only reads — a declaration making it write, start, retry, last, be
 * automated or be handed on is refused where it was written.
 */
class AStepAnsweredLiveOnlyReadsTest {

    private static final String LAB = """
            {"code":"lab","face":"r5",
             "purposes":{"find-subject":"A person's code finds them in the system the place reaches"},
             "types":[{"name":"Parameters","identity":"internal","handling":"operational"},
                      {"name":"Communication","identity":"internal","handling":"operational"}],
             "steps":[{"code":"lab.subject.find","slots":{"ask":"Parameters"}%s}]}""";

    private static TenantSpec.Step declared(String more) {
        return TenantSpec.parse(LAB.formatted(more)).steps().get(0);
    }

    @Test
    @DisplayName("a step answered live names the fields of its answer and is a row of the register for the "
            + "purpose its slot serves; a step without it is work")
    @Proving(DboPromises.PROC_A_STEP_ANSWERED_LIVE_ONLY_READS)
    void aStepAnsweredLiveNamesItsAnswerAndItsPurpose() {
        TenantSpec.Step call = declared(
                ",\"live\":{\"answers\":[\"reference\",\"orders\"]},\"registerPurpose\":\"find-subject\"");
        TenantSpec.Step work = declared("");

        assertTrue(call.answeredLive());
        assertEquals(List.of("reference", "orders"), call.live().answers());
        assertFalse(work.answeredLive(), "a step not declared live was taken for a call");
        assertNull(work.live());
        List<FleetRegister.Row> rows = FleetRegister.own(List.of(call));
        assertEquals(1, rows.size(), "a call's purpose put no row on the register: " + rows);
        assertEquals("find-subject", rows.get(0).purpose().code());
        assertFalse(rows.get(0).required(), "a call's purpose was required");
    }

    @Test
    @DisplayName("a step answered live that writes, starts, retries, lasts, is automated, awaits, is handed "
            + "on, lets its holders start work, names no answer is refused where it was "
            + "written")
    @Proving(DboPromises.PROC_A_STEP_ANSWERED_LIVE_ONLY_READS)
    void aStepAnsweredLiveThatWouldKeepAnythingIsRefused() {
        String live = ",\"live\":{\"answers\":[\"reference\"]}";
        List<String> keeping = List.of(
                ",\"writes\":[\"Communication\"]",
                ",\"starts\":{\"change\":\"Parameters\",\"keep\":\"P7D\",\"where\":\"origin\"}",
                ",\"retry\":{\"on\":[\"unreachable\"],\"after\":\"PT5S\",\"attempts\":2}",
                ",\"lasts\":true",
                ",\"automate\":{\"when\":\"true\"}",
                ",\"awaits\":\"records\"",
                ",\"handsTo\":\"provider\"",
                ",\"holdersStart\":[\"lab.subject.find\"]");
        for (String more : keeping) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> declared(live + more), "a call declared with " + more + " was taken");
            assertTrue(refused.getMessage().contains("answered live"),
                    "refused for something else than being a call: " + refused.getMessage());
        }
        IllegalArgumentException noAnswer = assertThrows(IllegalArgumentException.class,
                () -> declared(",\"live\":{\"answers\":[]}"));
        assertTrue(noAnswer.getMessage().contains("names no field of its answer"), noAnswer.getMessage());
        assertEquals(List.of("reference"), declared(live).live().answers(),
                "the same call with nothing kept was refused");
    }
}
