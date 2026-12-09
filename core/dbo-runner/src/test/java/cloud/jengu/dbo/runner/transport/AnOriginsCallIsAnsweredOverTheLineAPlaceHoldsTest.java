package cloud.jengu.dbo.runner.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloud.jengu.dbo.core.api.StoreUnreachableException;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.runner.Lane;
import cloud.jengu.dbo.runner.http.HttpLane;
import cloud.jengu.dbo.runner.http.LaneHandler;
import cloud.jengu.dbo.work.Executor;
import cloud.jengu.dbo.work.Scope;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * An origin calls one of its places over the request the place holds open at it (decision 014): the origin's door
 * here is the lane's own, on a real HTTP server, and the place reads it through the lane it already holds.
 */
class AnOriginsCallIsAnsweredOverTheLineAPlaceHoldsTest {

    private static final String FIND = "clinic.patient.find";

    private final PlaceCalls calls = new PlaceCalls();
    private final List<AutoCloseable> opened = new CopyOnWriteArrayList<>();

    @AfterEach
    void closeEverything() throws Exception {
        for (AutoCloseable one : opened) {
            one.close();
        }
    }

    @Test
    @DisplayName("a place holding its line answers its origin's call in the same exchange, within five seconds, "
            + "and nothing of the call is left at the origin")
    @Proving(DboPromises.SYNC_A_PLACE_ANSWERS_ITS_ORIGINS_CALL_WITHIN_SECONDS)
    void aPlaceHoldingItsLineAnswersTheCall() throws Exception {
        line("site-a", answering(FIND, slots -> Map.of("found", "Mari " + slots.get("code"))));

        long began = System.nanoTime();
        PlaceCalls.Outcome outcome = calls.ask("site-a", FIND, Map.of("code", "4711"));
        Duration took = Duration.ofNanos(System.nanoTime() - began);

        assertEquals(new PlaceCalls.Outcome.Answered(Map.of("found", "Mari 4711")), outcome);
        assertTrue(took.compareTo(PlaceCalls.WAIT) < 0, "answered in " + took);
        assertEquals(Duration.ofSeconds(5), PlaceCalls.WAIT);
        assertEquals(0, calls.unanswered("site-a"), "something of the call stayed at the origin");
        assertEquals(new PlaceCalls.Outcome.Answered(Map.of("found", "Mari 9")),
                calls.ask("site-a", FIND, Map.of("code", "9")), "the line was not held again");
    }

    @Test
    @DisplayName("a call to a place holding no line, or answering no such kind, is told at once it is not "
            + "connected")
    @Proving(DboPromises.SYNC_A_CALL_TO_A_PLACE_THAT_CANNOT_ANSWER_IS_TOLD_SO)
    void aPlaceNotHoldingItsLineIsSaidAtOnceNotToBeConnected() throws Exception {
        long began = System.nanoTime();
        PlaceCalls.Outcome nobody = calls.ask("site-a", FIND, Map.of());
        Duration took = Duration.ofNanos(System.nanoTime() - began);

        assertInstanceOf(PlaceCalls.Outcome.NotConnected.class, nobody);
        assertTrue(took.compareTo(Duration.ofSeconds(1)) < 0, "told after " + took);

        line("site-a", answering(FIND, slots -> Map.of()));
        assertInstanceOf(PlaceCalls.Outcome.NotConnected.class,
                calls.ask("site-a", "clinic.device.state", Map.of()), "a kind the place does not answer");
    }

    @Test
    @DisplayName("a call the place cannot answer is told why, and one it does not answer in time is told it did "
            + "not answer")
    @Proving(DboPromises.SYNC_A_CALL_TO_A_PLACE_THAT_CANNOT_ANSWER_IS_TOLD_SO)
    void aPlaceThatCannotAnswerSaysWhyAndOneTooSlowIsNotWaitedFor() throws Exception {
        line("site-a", answering(FIND, slots -> {
            if ("slow".equals(slots.get("code"))) {
                sleep(Duration.ofSeconds(2));
                return Map.of("found", "late");
            }
            throw new IllegalStateException("the lab system is down");
        }));

        assertEquals(new PlaceCalls.Outcome.Failed("the lab system is down"),
                calls.ask("site-a", FIND, Map.of("code", "1")));
        assertInstanceOf(PlaceCalls.Outcome.NoAnswer.class,
                calls.ask("site-a", FIND, Map.of("code", "slow"), Duration.ofMillis(300)));
        assertEquals(0, calls.unanswered("site-a"), "a call given up on was kept");
    }

    @Test
    @DisplayName("a place whose line drops opens it again, waiting twice as long each time and never more than a "
            + "minute, and answers the next call as before")
    @Proving(DboPromises.SYNC_A_PLACE_HOLDS_ITS_LINE_FOR_CALLS_AGAIN_AFTER_IT_DROPS)
    void aDroppedLineIsOpenedAgain() throws Exception {
        Calls toTheOrigin = origin("site-a");
        AtomicInteger drops = new AtomicInteger(8);
        Calls dropping = (kinds, answered) -> {
            if (drops.getAndDecrement() > 0) {
                throw new StoreUnreachableException("the link dropped");
            }
            return toTheOrigin.hold(kinds, answered);
        };
        List<Duration> waited = new CopyOnWriteArrayList<>();
        opened.add(new CallLine("site-a", dropping, List.of(answering(FIND, slots -> Map.of("found", "again"))),
                wait -> waited.add(wait)));
        awaitConnected("site-a");

        assertEquals(List.of(1L, 2L, 4L, 8L, 16L, 32L, 60L, 60L),
                waited.stream().map(Duration::toSeconds).toList());
        assertEquals(new PlaceCalls.Outcome.Answered(Map.of("found", "again")),
                calls.ask("site-a", FIND, Map.of()));
    }

    @Test
    @DisplayName("only a credential holding a place may hold a line for calls")
    @Proving(DboPromises.SYNC_A_PLACE_HOLDS_ITS_LINE_FOR_CALLS_AGAIN_AFTER_IT_DROPS)
    void onlyAPlaceHoldsALine() throws Exception {
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> origin("worker").hold(java.util.Set.of(FIND), null));

        assertTrue(refused.getMessage().contains("holds no place"), refused.getMessage());
        assertTrue(!calls.connected("worker"), "a worker's request was held as a place's");
    }

    // --- the origin's door, and a place reaching it ---------------------------------------------------------

    /** The origin's line for calls as a participant reaches it: its lane's own door, on a real server. */
    private Calls origin(String participant) throws Exception {
        LaneVerbService verbs = new LaneVerbService(
                authorization -> {
                    String who = authorization.substring("Bearer ".length());
                    return new Access.Grant(who, Lane.Entitlement.ofSteps(), false, who.startsWith("site-"));
                },
                null,
                (asking, identity, entitlement) -> {
                    throw new AssertionError("a call reached a lane");
                },
                Optional::empty, calls);
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/work", new LaneHandler("/work", verbs));
        server.start();
        opened.add(() -> server.stop(0));
        return HttpLane.to(URI.create("http://localhost:" + server.getAddress().getPort() + "/work"),
                        () -> participant, "clinic", participant,
                        new Executor(participant, "1", "example.site", Scope.BASELINE))
                .origin().calls();
    }

    private void line(String place, Calls.Answerer answerer) throws Exception {
        opened.add(CallLine.open(place, origin(place), List.of(answerer)));
        awaitConnected(place);
    }

    private void awaitConnected(String place) throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!calls.connected(place) && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertTrue(calls.connected(place), place + " never held its line");
    }

    private static Calls.Answerer answering(String kind,
            java.util.function.Function<Map<String, Object>, Map<String, Object>> answer) {
        return new Calls.Answerer() {
            @Override
            public String kind() {
                return kind;
            }

            @Override
            public Map<String, Object> answer(Map<String, Object> slots) {
                return answer.apply(slots);
            }
        };
    }

    private static void sleep(Duration wait) {
        try {
            Thread.sleep(wait);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
