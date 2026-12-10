package cloud.jengu.dbo.runner.transport;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * A place holding its line for calls open (decision 014): a request held at its origin, the answer to each call it
 * is handed sent with the next request, and the request opened again when the origin cannot be reached, waiting a
 * little longer each time and no longer than a minute.
 *
 * <p>The place opens it, as it opens its lane: the origin never connects to a place. One thread of its own, so a
 * call never waits behind the lane's sweep, and a call the place cannot answer is answered with why. Each call's
 * asker is checked here against the origin's keys before anything answers it.
 */
public final class CallLine implements AutoCloseable {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(CallLine.class);

    static final Duration FIRST_RETRY = Duration.ofSeconds(1);
    static final Duration LAST_RETRY = Duration.ofSeconds(60);

    private final String place;
    private final Calls calls;
    private final Map<String, Calls.Answerer> answerers;
    private final Calls.Askers askers;
    private final Calls.Trail trail;
    private final Function<Duration, Boolean> pause;
    private final Thread thread;
    private volatile boolean open = true;

    /**
     * Starts holding the line.
     *
     * @param place     the place, as its log says it
     * @param calls     the line to its origin
     * @param askers    who checks each call's asker against the origin's keys
     * @param answerers what answers each kind this place takes
     */
    public static CallLine open(String place, Calls calls, Calls.Askers askers,
            Iterable<Calls.Answerer> answerers) {
        return open(place, calls, askers, answerers, Calls.Trail.NONE);
    }

    /** The same, telling the place's trail how each call ended. */
    public static CallLine open(String place, Calls calls, Calls.Askers askers,
            Iterable<Calls.Answerer> answerers, Calls.Trail trail) {
        return new CallLine(place, calls, askers, answerers, trail, CallLine::sleep);
    }

    CallLine(String place, Calls calls, Calls.Askers askers, Iterable<Calls.Answerer> answerers,
            Function<Duration, Boolean> pause) {
        this(place, calls, askers, answerers, Calls.Trail.NONE, pause);
    }

    CallLine(String place, Calls calls, Calls.Askers askers, Iterable<Calls.Answerer> answerers,
            Calls.Trail trail, Function<Duration, Boolean> pause) {
        this.place = place;
        this.calls = calls;
        this.askers = askers;
        this.trail = trail;
        Map<String, Calls.Answerer> byKind = new java.util.LinkedHashMap<>();
        answerers.forEach(answerer -> byKind.put(answerer.kind(), answerer));
        this.answerers = Map.copyOf(byKind);
        this.pause = pause;
        this.thread = Thread.ofVirtual().name("dbo-calls-" + place).start(this::hold);
    }

    /** The kinds this place answers. */
    public Set<String> kinds() {
        return answerers.keySet();
    }

    private void hold() {
        CallAnswer answered = null;
        Duration retry = FIRST_RETRY;
        boolean away = false;
        while (open) {
            Optional<Call> call;
            try {
                call = calls.hold(answerers.keySet(), answered);
            } catch (RuntimeException failed) {
                if (!open) {
                    return;
                }
                // The answer it carried is lost with the request: its asker is told the place did not answer.
                answered = null;
                if (!away) {
                    LOG.warn("{}: the line for calls to its origin dropped ({}); opening it again", place,
                            failed.getMessage());
                    away = true;
                }
                if (!pause.apply(retry)) {
                    return;
                }
                retry = retry.multipliedBy(2).compareTo(LAST_RETRY) > 0 ? LAST_RETRY : retry.multipliedBy(2);
                continue;
            }
            if (away) {
                LOG.info("{}: the line for calls to its origin is held again", place);
                away = false;
            }
            retry = FIRST_RETRY;
            answered = call.map(this::answer).orElse(null);
        }
    }

    private CallAnswer answer(Call call) {
        // The asker is checked here, against the origin's keys, before anything answers: the place takes nobody's
        // word for who asked, its origin's included.
        java.util.Optional<Calls.Asker> asker;
        try {
            asker = call.askedBy() == null ? java.util.Optional.empty() : askers.verified(call.askedBy());
        } catch (RuntimeException unchecked) {
            asker = java.util.Optional.empty();
        }
        if (asker.isEmpty()) {
            return ended(call, asker, Calls.Ended.REFUSED, "this place could not check who asked", null);
        }
        Calls.Answerer answerer = answerers.get(call.kind());
        if (answerer == null) {
            return ended(call, asker, Calls.Ended.REFUSED,
                    "this place answers no call of kind '" + call.kind() + "'", null);
        }
        try {
            return ended(call, asker, Calls.Ended.ANSWERED, null, answerer.answered(asker.get(), call.slots()));
        } catch (Calls.Refused refused) {
            return ended(call, asker, Calls.Ended.REFUSED, String.valueOf(refused.getMessage()), null);
        } catch (RuntimeException cannot) {
            return ended(call, asker, Calls.Ended.FAILED, String.valueOf(cannot.getMessage()), null);
        }
    }

    /** The call's answer, its ending told to the place's trail first: a trail that cannot say it fails the call. */
    private CallAnswer ended(Call call, java.util.Optional<Calls.Asker> asker, Calls.Ended ended, String why,
            Calls.Answer answer) {
        try {
            trail.ended(call, asker, ended, why, answer);
        } catch (RuntimeException unsaid) {
            LOG.warn("{}: a call of kind '{}' could not be put on the trail, and is not answered: {}", place,
                    call.kind(), unsaid.getMessage());
            return CallAnswer.failed(call.key(), "this place could not keep its trail of the call");
        }
        return ended == Calls.Ended.ANSWERED
                ? CallAnswer.of(call.key(), answer.fields())
                : CallAnswer.failed(call.key(), why);
    }

    @Override
    public void close() {
        open = false;
        thread.interrupt();
    }

    @Override
    public String toString() {
        return "calls to " + place + " " + answerers.keySet().stream().collect(Collectors.joining(", ", "[", "]"));
    }

    private static boolean sleep(Duration wait) {
        try {
            Thread.sleep(wait);
            return true;
        } catch (InterruptedException closed) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
