package cloud.jengu.dbo.runner.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloud.jengu.dbo.core.api.StoreUnreachableException;
import cloud.jengu.dbo.core.wire.RecordWire;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.work.Executor;
import cloud.jengu.dbo.work.Scope;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A tenant restarting behind a proxy is answered for by the proxy: plain text, {@code no available
 * server}, with a 503. A place that read that as JSON failed every lane cycle with "Character n is
 * neither a decimal digit number …" — a parse error that named nothing of the tenant being away.
 */
class ALaneReadsAnAnswerForWhatItIsTest {

    @Test
    @DisplayName("a proxy's plain-text 503 while the tenant restarts is the link down, said with its words")
    @Proving(DboPromises.PROC_A_LANE_READS_AN_ANSWER_FOR_WHAT_IT_IS)
    void aProxysPlainTextServerErrorIsTheLinkDown() {
        WireLane lane = answeredWith(503, "no available server");

        StoreUnreachableException away = assertThrows(StoreUnreachableException.class,
                () -> lane.heartbeat(Map.of()));
        assertTrue(away.getMessage().contains("no available server"), away.getMessage());
        assertTrue(away.getMessage().contains("(503)"), away.getMessage());
    }

    @Test
    @DisplayName("a plain-text refusal that is not the tenant's is said as one, with its status")
    @Proving(DboPromises.PROC_A_LANE_READS_AN_ANSWER_FOR_WHAT_IT_IS)
    void aPlainTextRefusalIsSaidAsOne() {
        WireLane lane = answeredWith(404, "404 page not found");

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> lane.heartbeat(Map.of()));
        assertTrue(refused.getMessage().contains("(404)"), refused.getMessage());
        assertTrue(refused.getMessage().contains("page not found"), refused.getMessage());
    }

    @Test
    @DisplayName("text that only begins like JSON is refused, never read as part of a value")
    @Proving(DboPromises.PROC_A_LANE_READS_AN_ANSWER_FOR_WHAT_IT_IS)
    void textThatOnlyBeginsLikeJsonIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> RecordWire.read("404 page not found"));
        assertThrows(IllegalArgumentException.class, () -> RecordWire.read("no available server"));
        assertThrows(IllegalArgumentException.class, () -> RecordWire.read("{\"result\":1} trailing"));
        assertThrows(IllegalArgumentException.class, () -> RecordWire.read("   "));
        assertEquals(404L, RecordWire.read(" 404 "), "a number alone is still a number");
        assertEquals(Map.of("result", true), RecordWire.read("{\"result\": true}\n"));
    }

    /** A lane whose every verb is answered with this status and body, as a proxy in front of the tenant answers. */
    private static WireLane answeredWith(int status, String body) {
        return new WireLane((verb, sent) -> new WireLane.Reply(status, body), "hospital", "worker",
                new Executor("worker", "1", "example.worker", Scope.BASELINE), null, null, null) {
        };
    }
}
