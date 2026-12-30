package cloud.jengu.dbo.tenant;

import cloud.jengu.dbo.telemetry.Label;
import cloud.jengu.dbo.telemetry.Labels;
import cloud.jengu.dbo.telemetry.Span;
import cloud.jengu.dbo.telemetry.Telemetry;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * How long each stage of one tenant's bring-up took: one span under the tenant
 * with a part per stage, and said in its log — a stage that takes long as soon
 * as it ends, every stage together once the tenant is up. A bring-up that took
 * minutes otherwise said only its total, and which of its stages held it — its
 * database, its keys, its face — could not be told afterwards.
 */
final class BringUpStages {

    private static final Logger LOG = LoggerFactory.getLogger("dbo.tenant");

    /** A stage at least this long is said the moment it ends. */
    static final long LONG_MILLIS = 10_000;

    static final String SPAN = "dbo.tenant.bring-up";
    static final String STAGE = "dbo.tenant.bring-up.stage";

    private final String code;
    private final LongSupplier clock;
    private final Span span;
    private final List<String> stages = new ArrayList<>();
    private long since;
    private long sinceNanos;

    BringUpStages(String code, Telemetry telemetry) {
        this(code, telemetry, () -> System.nanoTime() / 1_000_000);
    }

    BringUpStages(String code, Telemetry telemetry, LongSupplier millis) {
        this.code = code;
        this.clock = millis;
        this.since = millis.getAsLong();
        this.sinceNanos = System.nanoTime();
        this.span = (telemetry == null ? Telemetry.none() : telemetry)
                .span(SPAN, Labels.of(Label.TENANT, code));
    }

    /** The stage named has ended: how long it took is kept, and said at once where it took long. */
    void reached(String stage) {
        long now = clock.getAsLong();
        long took = now - since;
        since = now;
        long nowNanos = System.nanoTime();
        span.part(STAGE, Labels.of(Label.STAGE, stage), sinceNanos);
        sinceNanos = nowNanos;
        stages.add(stage + "=" + took + "ms");
        if (took >= LONG_MILLIS) {
            LOG.warn("tenant bring-up stage took long: code={} stage={} in {}ms", code, stage, took);
        }
    }

    /** Every stage so far, in order: {@code decided=3ms provisioned=12ms …}. */
    String stages() {
        return String.join(" ", stages);
    }

    /** The tenant is up: every stage said once, and its span ended. */
    void said() {
        LOG.info("tenant bring-up stages: code={} {}", code, stages());
        span.ended("up").close();
    }

    /** The bring-up threw: the stages it got through said, and its span ended as failed. */
    void failed() {
        LOG.warn("tenant bring-up failed after stages: code={} {}", code, stages());
        span.failed("failed").close();
    }
}
