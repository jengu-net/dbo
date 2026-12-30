package cloud.jengu.dbo.telemetry;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A span is timed work placed under the work it was opened in, said only in
 * the seam's closed vocabulary.
 */
class ASpanIsPartOfTheWorkItWasOpenedInTest {

    /** Keeps what ends, and every duration a span is also reported as. */
    static class Keeping implements Telemetry {
        final List<Span> ended = new CopyOnWriteArrayList<>();
        final List<String> observed = new CopyOnWriteArrayList<>();

        @Override
        public void counted(String name, long delta, Labels labels) {
        }

        @Override
        public void observed(String name, Duration took, Labels labels) {
            observed.add(name + " " + labels.asMap());
        }

        @Override
        public void level(String name, long value, Labels labels) {
        }

        @Override
        public void ended(Span span) {
            ended.add(span);
            Telemetry.super.ended(span);
        }
    }

    @Test
    @DisplayName("a span opened inside another on the same thread is its part, and closing it "
            + "makes the outer one current again")
    void spansNestOnTheirThread() {
        Keeping keeping = new Keeping();
        Span outer = keeping.span("dbo.tenant.bring-up", Labels.of(Label.TENANT, "rh"));
        Span inner = keeping.span("dbo.run", Labels.of(Label.STEP, "assess"));
        inner.close();
        Span next = keeping.span("dbo.run", Labels.none());
        next.close();
        outer.close();
        Span after = keeping.span("dbo.run", Labels.none());
        after.close();

        assertNull(outer.parentId(), "the outer span is the root of its trace");
        assertEquals(outer.spanId(), inner.parentId());
        assertEquals(outer.traceId(), inner.traceId());
        assertEquals(outer.spanId(), next.parentId(), "closing a part restores the one it was in");
        assertNull(after.parentId(), "once the outer is closed, new work is a trace of its own");
        assertNotEquals(outer.traceId(), after.traceId());
        assertEquals(32, outer.traceId().length());
        assertEquals(16, outer.spanId().length());
    }

    @Test
    @DisplayName("a part known only once it is over is placed under its span, from when it began, "
            + "carrying the span's labels and its own")
    void aPartIsRecordedFromWhenItBegan() throws Exception {
        Keeping keeping = new Keeping();
        try (Span bringUp = keeping.span("dbo.tenant.bring-up", Labels.of(Label.TENANT, "rh"))) {
            long began = System.nanoTime();
            Thread.sleep(20);
            Span stage = bringUp.part("dbo.tenant.bring-up.stage",
                    Labels.of(Label.STAGE, "working key resolved"), began);

            assertEquals(bringUp.spanId(), stage.parentId());
            assertTrue(stage.took().toMillis() >= 20, "timed from when it began: " + stage.took());
            assertEquals("rh", stage.labels().asMap().get(Label.TENANT));
            assertEquals("working key resolved", stage.labels().asMap().get(Label.STAGE));
        }
    }

    @Test
    @DisplayName("how a span ended is one word among its labels, a failure is marked as one, and "
            + "every span is also a duration under its own name")
    void howItEndedIsAWord() {
        Keeping keeping = new Keeping();
        try (Span run = keeping.span("dbo.run", Labels.of(Label.TENANT, "rh"))) {
            run.failed("released");
        }
        Span run = keeping.ended.get(0);

        assertTrue(run.isFailed());
        assertEquals("released", run.labels().asMap().get(Label.OUTCOME));
        assertEquals(List.of("dbo.run {TENANT=rh, OUTCOME=released}"), keeping.observed);
    }

    @Test
    @DisplayName("closing twice reports once, and an exporter that throws costs the work nothing")
    void closingIsOnceAndSafe() {
        Keeping keeping = new Keeping();
        Span span = keeping.span("dbo.run", Labels.none());
        span.close();
        span.close();
        assertEquals(1, keeping.ended.size());

        Telemetry throwing = new Keeping() {
            @Override
            public void ended(Span span) {
                throw new IllegalStateException("collector gone");
            }
        };
        throwing.span("dbo.run", Labels.none()).close();
    }
}
