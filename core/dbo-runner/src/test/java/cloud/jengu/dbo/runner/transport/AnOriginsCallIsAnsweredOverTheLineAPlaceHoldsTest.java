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

    /** Who the origin signs in, as its places are told. */
    private static final Calls.Vouching VOUCHING = new Calls.Vouching("https://clinic.example/t/clinic/oidc",
            "{\"keys\":[]}");

    /** A token the place's check takes for Dr. Mari Tamm; any other it takes for nobody. */
    private static final String MARI = "token-of-mari";

    private static final Calls.Askers ASKERS = token -> MARI.equals(token)
            ? Optional.of(new Calls.Asker("mari", "Practitioner/mari", List.of(), List.of("doctor")))
            : Optional.empty();

    private final PlaceCalls calls = new PlaceCalls(() -> VOUCHING);
    private final List<AutoCloseable> opened = new CopyOnWriteArrayList<>();

    @AfterEach
    void closeEverything() throws Exception {
        // The lines before the servers they hold requests at: a line left running against a stopped server
        // would knock on a port another test may be given next.
        for (AutoCloseable one : opened.reversed()) {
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
        PlaceCalls.Outcome outcome = calls.ask("site-a", FIND, Map.of("code", "4711"), MARI);
        Duration took = Duration.ofNanos(System.nanoTime() - began);

        assertEquals(new PlaceCalls.Outcome.Answered(Map.of("found", "Mari 4711")), outcome);
        assertTrue(took.compareTo(PlaceCalls.WAIT) < 0, "answered in " + took);
        assertEquals(Duration.ofSeconds(5), PlaceCalls.WAIT);
        assertEquals(0, calls.unanswered("site-a"), "something of the call stayed at the origin");
        assertEquals(new PlaceCalls.Outcome.Answered(Map.of("found", "Mari 9")),
                calls.ask("site-a", FIND, Map.of("code", "9"), MARI), "the line was not held again");
    }

    @Test
    @DisplayName("a call to a place holding no line, or answering no such kind, is told at once it is not "
            + "connected")
    @Proving(DboPromises.SYNC_A_CALL_TO_A_PLACE_THAT_CANNOT_ANSWER_IS_TOLD_SO)
    void aPlaceNotHoldingItsLineIsSaidAtOnceNotToBeConnected() throws Exception {
        long began = System.nanoTime();
        PlaceCalls.Outcome nobody = calls.ask("site-a", FIND, Map.of(), MARI);
        Duration took = Duration.ofNanos(System.nanoTime() - began);

        assertInstanceOf(PlaceCalls.Outcome.NotConnected.class, nobody);
        assertTrue(took.compareTo(Duration.ofSeconds(1)) < 0, "told after " + took);

        line("site-a", answering(FIND, slots -> Map.of()));
        assertInstanceOf(PlaceCalls.Outcome.NotConnected.class,
                calls.ask("site-a", "clinic.device.state", Map.of(), MARI), "a kind the place does not answer");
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
                calls.ask("site-a", FIND, Map.of("code", "1"), MARI));
        assertInstanceOf(PlaceCalls.Outcome.NoAnswer.class,
                calls.ask("site-a", FIND, Map.of("code", "slow"), MARI, Duration.ofMillis(300)));
        assertEquals(0, calls.unanswered("site-a"), "a call given up on was kept");
    }

    @Test
    @DisplayName("a place whose line drops opens it again, waiting twice as long each time and never more than a "
            + "minute, and answers the next call as before")
    @Proving(DboPromises.SYNC_A_PLACE_HOLDS_ITS_LINE_FOR_CALLS_AGAIN_AFTER_IT_DROPS)
    void aDroppedLineIsOpenedAgain() throws Exception {
        Calls toTheOrigin = origin("site-a");
        AtomicInteger drops = new AtomicInteger(8);
        Calls dropping = new Calls() {
            @Override
            public Optional<Call> hold(java.util.Set<String> kinds, CallAnswer answered) {
                if (drops.getAndDecrement() > 0) {
                    throw new StoreUnreachableException("the link dropped");
                }
                return toTheOrigin.hold(kinds, answered);
            }

            @Override
            public Vouching vouching() {
                return toTheOrigin.vouching();
            }
        };
        List<Duration> waited = new CopyOnWriteArrayList<>();
        opened.add(new CallLine("site-a", dropping, ASKERS, List.of(answering(FIND, slots -> Map.of("found", "again"))),
                wait -> waited.add(wait)));
        awaitConnected("site-a");

        assertEquals(List.of(1L, 2L, 4L, 8L, 16L, 32L, 60L, 60L),
                waited.stream().map(Duration::toSeconds).toList());
        assertEquals(new PlaceCalls.Outcome.Answered(Map.of("found", "again")),
                calls.ask("site-a", FIND, Map.of(), MARI));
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

    @Test
    @DisplayName("a place answers a call only for a person it checked itself, and the answer knows who asked")
    @Proving(DboPromises.SYNC_A_PLACE_ANSWERS_ONLY_A_PERSON_ITS_ORIGIN_SIGNED_IN)
    void aPlaceAnswersOnlyAnAskerItChecked() throws Exception {
        AtomicInteger answered = new AtomicInteger();
        line("site-a", answering(FIND, (asker, slots) -> {
            answered.incrementAndGet();
            return Map.of("for", asker.person(), "as", asker.roles());
        }));

        assertEquals(new PlaceCalls.Outcome.Answered(Map.of("for", "Practitioner/mari", "as", List.of("doctor"))),
                calls.ask("site-a", FIND, Map.of(), MARI));
        assertEquals(new PlaceCalls.Outcome.Failed("this place could not check who asked"),
                calls.ask("site-a", FIND, Map.of(), "token-of-somebody-else"));
        assertEquals(new PlaceCalls.Outcome.Failed("this place could not check who asked"),
                calls.ask("site-a", FIND, Map.of(), null));
        assertEquals(1, answered.get(), "a call was answered for somebody the place could not check");
    }

    @Test
    @DisplayName("a place learns who signs its origin's people in over its own link, and nobody else does")
    @Proving(DboPromises.SYNC_A_PLACE_ANSWERS_ONLY_A_PERSON_ITS_ORIGIN_SIGNED_IN)
    void theOriginsKeysReachOnlyItsPlaces() throws Exception {
        assertEquals(VOUCHING, origin("site-a").vouching());

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> origin("worker").vouching());
        assertTrue(refused.getMessage().contains("holds no place"), refused.getMessage());
    }

    @Test
    @DisplayName("the place's trail is told how every call ended, and a call it cannot be told of is not answered")
    @Proving(DboPromises.SYNC_EVERY_CALL_TO_A_PLACE_IS_ON_ITS_TRAIL)
    void everyCallsEndingIsToldToTheTrail() throws Exception {
        List<String> told = new CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean keeping = new java.util.concurrent.atomic.AtomicBoolean(true);
        Calls.Trail trail = (call, asker, ended, why, answer) -> {
            if (!keeping.get()) {
                throw new IllegalStateException("the trail is full");
            }
            told.add(ended + " " + asker.map(Calls.Asker::person).orElse("-")
                    + (answer == null ? "" : " " + answer.subject()));
        };
        opened.add(new CallLine("site-a", origin("site-a"), ASKERS, List.of(new Calls.Answerer() {
            @Override
            public String kind() {
                return FIND;
            }

            @Override
            public Map<String, Object> answer(Calls.Asker asker, Map<String, Object> slots) {
                return answered(asker, slots).fields();
            }

            @Override
            public Calls.Answer answered(Calls.Asker asker, Map<String, Object> slots) {
                return switch (String.valueOf(slots.get("code"))) {
                    case "refuse" -> throw new Calls.Refused("not agreed");
                    case "fail" -> throw new IllegalStateException("the lab system is down");
                    default -> new Calls.Answer(Map.of("found", 1), "PID-77", 1);
                };
            }
        }), trail, wait -> true));
        awaitConnected("site-a");

        calls.ask("site-a", FIND, Map.of("code", "1"), MARI);
        calls.ask("site-a", FIND, Map.of("code", "refuse"), MARI);
        calls.ask("site-a", FIND, Map.of("code", "fail"), MARI);
        calls.ask("site-a", FIND, Map.of("code", "1"), "token-of-somebody-else");
        assertEquals(List.of("ANSWERED Practitioner/mari PID-77", "REFUSED Practitioner/mari",
                "FAILED Practitioner/mari", "REFUSED -"), told);

        keeping.set(false);
        assertEquals(new PlaceCalls.Outcome.Failed("this place could not keep its trail of the call"),
                calls.ask("site-a", FIND, Map.of("code", "1"), MARI));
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
        opened.add(CallLine.open(place, origin(place), ASKERS, List.of(answerer)));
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
        return answering(kind, (asker, slots) -> answer.apply(slots));
    }

    private static Calls.Answerer answering(String kind,
            java.util.function.BiFunction<Calls.Asker, Map<String, Object>, Map<String, Object>> answer) {
        return new Calls.Answerer() {
            @Override
            public String kind() {
                return kind;
            }

            @Override
            public Map<String, Object> answer(Calls.Asker asker, Map<String, Object> slots) {
                return answer.apply(asker, slots);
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
