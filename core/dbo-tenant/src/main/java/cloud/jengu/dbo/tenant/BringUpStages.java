package cloud.jengu.dbo.tenant;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * How long each stage of one tenant's bring-up took, said in its log: a stage that takes long is said as soon as it
 * ends, and every stage together once the tenant is mounted. A bring-up that took minutes otherwise said only its
 * total, and which of its stages held it — its database, its keys, its face — could not be told afterwards.
 */
final class BringUpStages {

    private static final Logger LOG = LoggerFactory.getLogger("dbo.tenant");

    /** A stage at least this long is said the moment it ends. */
    static final long LONG_MILLIS = 10_000;

    private final String code;
    private final LongSupplier clock;
    private final List<String> stages = new ArrayList<>();
    private long since;

    BringUpStages(String code) {
        this(code, () -> System.nanoTime() / 1_000_000);
    }

    BringUpStages(String code, LongSupplier millis) {
        this.code = code;
        this.clock = millis;
        this.since = millis.getAsLong();
    }

    /** The stage named has ended: how long it took is kept, and said at once where it took long. */
    void reached(String stage) {
        long now = clock.getAsLong();
        long took = now - since;
        since = now;
        stages.add(stage + "=" + took + "ms");
        if (took >= LONG_MILLIS) {
            LOG.warn("tenant bring-up stage took long: code={} stage={} in {}ms", code, stage, took);
        }
    }

    /** Every stage so far, in order: {@code decided=3ms provisioned=12ms …}. */
    String stages() {
        return String.join(" ", stages);
    }

    /** Every stage, said once. */
    void said() {
        LOG.info("tenant bring-up stages: code={} {}", code, stages());
    }
}
