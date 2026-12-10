package cloud.jengu.dbo.tenant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.runner.transport.Calls;
import cloud.jengu.dbo.tenant.api.RegisterStanding;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** A person asks a place one kind of call only so often (decision 014), every call counted, refused or not. */
class APersonAsksAPlaceOnlySoOftenTest {

    /** A clock the test moves. */
    private static final class Moving extends Clock {
        private Instant now = Instant.parse("2026-12-10T09:00:00Z");

        void pass(Duration time) {
            now = now.plus(time);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }

    private final Moving clock = new Moving();
    private final CallRate rate = new CallRate(clock, CallRate.PER_MINUTE);

    @Test
    @DisplayName("thirty calls of one kind in a minute are admitted, the next is not, and a minute later they are "
            + "again — for that person and kind alone")
    @Proving(DboPromises.SYNC_A_PERSON_ASKS_A_PLACE_ONLY_SO_OFTEN)
    void thirtyAMinutePerPersonAndKind() {
        assertEquals(30, CallRate.PER_MINUTE);
        for (int i = 0; i < CallRate.PER_MINUTE; i++) {
            assertTrue(rate.admits("mari", "lab.subject.find"), "call " + (i + 1));
            clock.pass(Duration.ofSeconds(1));
        }
        assertFalse(rate.admits("mari", "lab.subject.find"), "the thirty-first in a minute");
        assertTrue(rate.admits("pat", "lab.subject.find"), "another person was held back");
        assertTrue(rate.admits("mari", "lab.device.state"), "another kind was held back");

        // The first was asked at 09:00:00 and it is 09:01:00 now: that one has left the minute, and no other.
        clock.pass(Duration.ofSeconds(30));
        assertTrue(rate.admits("mari", "lab.subject.find"), "a minute after the first, one more is admitted");
        assertFalse(rate.admits("mari", "lab.subject.find"));
    }

    @Test
    @DisplayName("calls the place refuses count too, and the one past the rate is refused for it")
    @Proving(DboPromises.SYNC_A_PERSON_ASKS_A_PLACE_ONLY_SO_OFTEN)
    void refusedCallsCountAndThePastOneIsRefusedForTheRate() {
        TenantSpec lab = TenantSpec.parse("""
                {"code":"lab","face":"r5",
                 "purposes":{"find-subject":"A person's code finds them"},
                 "types":[{"name":"Parameters","identity":"internal","handling":"operational"}],
                 "steps":[{"code":"lab.subject.find","slots":{"code":"Parameters"},
                           "live":{"answers":["reference"]},"registerPurpose":"find-subject"}]}""");
        CallMembrane membrane = new CallMembrane(() -> lab,
                () -> new RegisterStanding.Standing(Map.of(), Set.of(), null, null), rate);
        Calls.Answerer find = membrane.around(new Calls.Answerer() {
            @Override
            public String kind() {
                return "lab.subject.find";
            }

            @Override
            public Map<String, Object> answer(Calls.Asker asker, Map<String, Object> slots) {
                return Map.of("reference", "PID-77");
            }
        });
        Calls.Asker mari = new Calls.Asker("mari", "Practitioner/mari", List.of("work/lab.*"), List.of());

        for (int i = 0; i < CallRate.PER_MINUTE; i++) {
            Calls.Refused notAgreed = assertThrows(Calls.Refused.class, () -> find.answer(mari, Map.of("code", "1")));
            assertTrue(notAgreed.getMessage().contains("register does not agree"), notAgreed.getMessage());
        }
        Calls.Refused tooOften = assertThrows(Calls.Refused.class, () -> find.answer(mari, Map.of("code", "1")));
        assertTrue(tooOften.getMessage().contains("more than 30 times in a minute"), tooOften.getMessage());
    }

    @Test
    @DisplayName("nobody who has not asked for a minute is counted any more")
    @Proving(DboPromises.SYNC_A_PERSON_ASKS_A_PLACE_ONLY_SO_OFTEN)
    void theCountsGoWhenNobodyAsks() {
        rate.admits("mari", "lab.subject.find");
        rate.admits("pat", "lab.subject.find");
        assertEquals(2, rate.counted());

        clock.pass(Duration.ofMinutes(1).plusSeconds(1));
        assertEquals(0, rate.counted());
    }
}
