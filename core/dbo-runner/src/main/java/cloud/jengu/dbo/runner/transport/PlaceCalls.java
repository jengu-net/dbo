package cloud.jengu.dbo.runner.transport;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A tenant's calls to its places, at the origin (decision 014): per place, the request it holds open and the calls
 * waiting for it. A call is handed to the place's held request, and the place's next request carries its answer back
 * to whoever asked; nothing of either outlives the answer, and a restart drops what was waiting.
 *
 * <p>A place with no request held is not connected, said at once rather than after the time a call may take. One
 * that has just been handed a call is between requests while it answers, and counts as connected for as long as a
 * call may wait.
 */
public final class PlaceCalls {

    /** How long an asker waits for a place's answer before it is told the place did not answer. */
    public static final Duration WAIT = Duration.ofSeconds(5);

    /** How long a request is held with no call before it is answered with none. */
    public static final Duration QUIET = Duration.ofSeconds(25);

    /** The longest a place may ask to be held: past it, proxies in front of places close the request. */
    public static final Duration LONGEST_QUIET = Duration.ofSeconds(60);

    /** What an asker is told. */
    public sealed interface Outcome {

        /** The place answered with these fields. */
        record Answered(Map<String, Object> fields) implements Outcome {}

        /** The place said it could not answer, and why. */
        record Failed(String reason) implements Outcome {}

        /** The place holds no request open: it is not connected, or does not answer this kind. */
        record NotConnected(String reason) implements Outcome {}

        /** The place took the call and gave no answer within the time a call may wait. */
        record NoAnswer() implements Outcome {}
    }

    private static final class Line {
        private final BlockingQueue<Call> calls = new LinkedBlockingQueue<>();
        private final Map<String, CompletableFuture<Outcome>> waiting = new ConcurrentHashMap<>();
        private final AtomicInteger held = new AtomicInteger();
        private volatile Instant lastSeen = Instant.EPOCH;
        private volatile Set<String> kinds = Set.of();
    }

    private final Clock clock;
    private final java.util.function.Supplier<Calls.Vouching> vouching;
    private final Map<String, Line> lines = new ConcurrentHashMap<>();

    /**
     * @param vouching who signs the tenant's people in, for its places to check a call's asker against
     */
    public PlaceCalls(java.util.function.Supplier<Calls.Vouching> vouching) {
        this(Clock.systemUTC(), vouching);
    }

    PlaceCalls(Clock clock, java.util.function.Supplier<Calls.Vouching> vouching) {
        this.clock = clock;
        this.vouching = vouching;
    }

    /** Who signs the tenant's people in, as its places check a call's asker. */
    public Calls.Vouching vouching() {
        return vouching.get();
    }

    /** Asks a place, waiting as long as a call may. */
    public Outcome ask(String place, String kind, Map<String, Object> slots, String askedBy) {
        return ask(place, kind, slots, askedBy, WAIT);
    }

    /**
     * Asks a place a call of a kind for a person and waits for its answer.
     *
     * @param place   the place asked, by the participant it reads as
     * @param askedBy the token the tenant signed the person asking in with: the place checks it itself, and answers
     *                nobody it cannot check
     */
    public Outcome ask(String place, String kind, Map<String, Object> slots, String askedBy, Duration wait) {
        Line line = lines.get(place);
        if (line == null || !connected(line)) {
            return new Outcome.NotConnected(place + " holds no request open for calls");
        }
        if (!line.kinds.contains(kind)) {
            return new Outcome.NotConnected(place + " answers no call of kind '" + kind + "'");
        }
        Call call = new Call(UUID.randomUUID().toString(), kind, slots, askedBy);
        CompletableFuture<Outcome> answer = new CompletableFuture<>();
        line.waiting.put(call.key(), answer);
        line.calls.add(call);
        try {
            return answer.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException late) {
            return new Outcome.NoAnswer();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Outcome.NoAnswer();
        } catch (ExecutionException impossible) {
            return new Outcome.Failed(String.valueOf(impossible.getCause()));
        } finally {
            line.waiting.remove(call.key());
            line.calls.remove(call);
        }
    }

    /**
     * A place's held request: the answer to the call it was last handed goes to its asker, and the request waits for
     * the next call for the place, or until it has been quiet as long as asked.
     *
     * @param place    the place holding, by the participant it reads as
     * @param kinds    the kinds of call it answers
     * @param answered its answer to the call it was last handed, or null
     * @return the next call, or empty once quiet
     */
    public Optional<Call> held(String place, Set<String> kinds, CallAnswer answered, Duration quiet)
            throws InterruptedException {
        Line line = lines.computeIfAbsent(place, p -> new Line());
        line.kinds = Set.copyOf(kinds);
        if (answered != null) {
            CompletableFuture<Outcome> asker = line.waiting.remove(answered.key());
            if (asker != null) {
                asker.complete(answered.failure() == null
                        ? new Outcome.Answered(answered.fields())
                        : new Outcome.Failed(answered.failure()));
            }
        }
        line.held.incrementAndGet();
        line.lastSeen = clock.instant();
        try {
            long until = System.nanoTime() + quiet.toNanos();
            while (true) {
                long left = until - System.nanoTime();
                if (left <= 0) {
                    return Optional.empty();
                }
                Call next = line.calls.poll(left, TimeUnit.NANOSECONDS);
                if (next == null) {
                    return Optional.empty();
                }
                // A call whose asker has given up is not handed on: nobody would read its answer.
                if (line.waiting.containsKey(next.key())) {
                    return Optional.of(next);
                }
            }
        } finally {
            line.held.decrementAndGet();
            line.lastSeen = clock.instant();
        }
    }

    /** How many calls to a place are waiting or handed and unanswered: none once each is answered or given up. */
    int unanswered(String place) {
        Line line = lines.get(place);
        return line == null ? 0 : line.waiting.size() + line.calls.size();
    }

    /** Whether a place holds a request open, or is between requests answering one. */
    public boolean connected(String place) {
        Line line = lines.get(place);
        return line != null && connected(line);
    }

    private boolean connected(Line line) {
        return line.held.get() > 0 || line.lastSeen.plus(WAIT).isAfter(clock.instant());
    }
}
