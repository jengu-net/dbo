package cloud.jengu.dbo.tenant;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How often a person may ask a place one kind of call (decision 014): {@value #PER_MINUTE} in any minute, every call they
 * ask counted, refused or not, so that probing is held as asking is. Counted in memory at the place: a call keeps
 * nothing, and a restart forgetting the counts lets at most one more minute's calls through.
 */
final class CallRate {

    /** How many calls of one kind a person may ask a place in any minute. */
    static final int PER_MINUTE = 30;

    static final Duration WINDOW = Duration.ofMinutes(1);

    private final Clock clock;
    private final int limit;
    private final Map<String, Deque<Instant>> asked = new ConcurrentHashMap<>();

    CallRate() {
        this(Clock.systemUTC(), PER_MINUTE);
    }

    CallRate(Clock clock, int limit) {
        this.clock = clock;
        this.limit = limit;
    }

    /** Counts this call, and says whether the person is within the rate for the kind. */
    boolean admits(String person, String kind) {
        if (asked.size() > 1024) {
            counted();
        }
        Instant now = clock.instant();
        Instant since = now.minus(WINDOW);
        String key = person + "\u0000" + kind;
        Deque<Instant> times = asked.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (times) {
            while (!times.isEmpty() && !times.peekFirst().isAfter(since)) {
                times.pollFirst();
            }
            boolean within = times.size() < limit;
            if (within) {
                times.addLast(now);
            }
            return within;
        }
    }

    /** How many people and kinds are being counted: none once a minute has passed with nobody asking. */
    int counted() {
        Instant since = clock.instant().minus(WINDOW);
        asked.entrySet().removeIf(entry -> {
            synchronized (entry.getValue()) {
                return entry.getValue().isEmpty() || !entry.getValue().peekLast().isAfter(since);
            }
        });
        return asked.size();
    }
}
