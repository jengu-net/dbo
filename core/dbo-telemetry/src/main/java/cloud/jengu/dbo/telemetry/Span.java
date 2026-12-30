package cloud.jengu.dbo.telemetry;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * One piece of work, timed, and placed under the work it was part of.
 *
 * <p><b>What a span may say.</b> Its name, which the code chose; its labels,
 * from the same closed {@link Label} set every measurement uses; how it ended,
 * as one word; and its ids. The ids are where identifiers belong — a trace
 * needs them, and as ids rather than labels they are never dimensions. Nothing
 * else: a span has no free text, so a record's contents cannot ride on it and
 * a failure's own words stay on the run.
 *
 * <p><b>Its parent is the span open on the same thread.</b> Work started inside
 * other work is part of it without anybody passing the parent along; a span
 * closed restores the one it was opened under. Work handed to another thread
 * starts a trace of its own.
 *
 * <p>Opened through {@link Telemetry#span}, closed with try-with-resources;
 * closing it hands it to {@link Telemetry#ended}, once.
 */
public final class Span implements AutoCloseable {

    private static final ThreadLocal<Span> CURRENT = new ThreadLocal<>();

    private final Telemetry telemetry;
    private final String name;
    private final String traceId;
    private final String spanId;
    private final String parentId;
    private final long startEpochNanos;
    private final long startNanoTime;
    private final Span previous;
    private final boolean current;
    private Labels labels;
    private String outcome;
    private boolean failed;
    private long endEpochNanos;
    private boolean closed;

    private Span(Telemetry telemetry, String name, Labels labels, Span parent, long startNanoTime,
            boolean current) {
        this.telemetry = telemetry;
        this.name = name;
        this.labels = labels == null ? Labels.none() : labels;
        this.traceId = parent == null ? hex(16) : parent.traceId;
        this.parentId = parent == null ? null : parent.spanId;
        this.spanId = hex(8);
        long now = System.nanoTime();
        this.startNanoTime = startNanoTime;
        this.startEpochNanos = epochNanos() - (now - startNanoTime);
        this.current = current;
        this.previous = current ? CURRENT.get() : null;
        if (current) {
            CURRENT.set(this);
        }
    }

    /** Opened now, under the span open on this thread, and open on it until closed. */
    static Span opened(Telemetry telemetry, String name, Labels labels) {
        return new Span(telemetry, name, labels, CURRENT.get(), System.nanoTime(), true);
    }

    /**
     * A part of this span that began at {@code startedNanoTime} (a
     * {@link System#nanoTime()} reading) and ends now — for work whose parts
     * are known only once each is over, such as the stages of a bring-up.
     */
    public Span part(String name, Labels labels, long startedNanoTime) {
        Span part = new Span(telemetry, name, this.labels.andAll(labels), this, startedNanoTime, false);
        part.close();
        return part;
    }

    /** Adds a label from the closed set. */
    public Span labelled(Label label, String value) {
        labels = labels.and(label, value);
        return this;
    }

    /** How it ended, as one word from the caller's fixed vocabulary. */
    public Span ended(String word) {
        this.outcome = word;
        return this;
    }

    /** It ended in a failure, said as one word; the failure's own words stay where the work is kept. */
    public Span failed(String word) {
        this.outcome = word;
        this.failed = true;
        return this;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        endEpochNanos = epochNanos();
        if (current && CURRENT.get() == this) {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
        try {
            telemetry.ended(this);
        } catch (RuntimeException ignored) {
            // Reporting is not a dependency of the work it reports on.
        }
    }

    public String name() {
        return name;
    }

    /** Its labels, with how it ended among them once it has. */
    public Labels labels() {
        return outcome == null ? labels : labels.and(Label.OUTCOME, outcome);
    }

    public String traceId() {
        return traceId;
    }

    public String spanId() {
        return spanId;
    }

    /** The span it was part of, or null at the root of its trace. */
    public String parentId() {
        return parentId;
    }

    public boolean isFailed() {
        return failed;
    }

    public long startEpochNanos() {
        return startEpochNanos;
    }

    public long endEpochNanos() {
        return endEpochNanos;
    }

    public Duration took() {
        return Duration.ofNanos(Math.max(0, endEpochNanos - startEpochNanos));
    }

    private static long epochNanos() {
        java.time.Instant now = java.time.Instant.now();
        return now.getEpochSecond() * 1_000_000_000L + now.getNano();
    }

    private static String hex(int bytes) {
        StringBuilder out = new StringBuilder(bytes * 2);
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < bytes; i++) {
            int b = random.nextInt(256);
            out.append(Character.forDigit(b >> 4, 16)).append(Character.forDigit(b & 0xf, 16));
        }
        return out.toString();
    }
}
