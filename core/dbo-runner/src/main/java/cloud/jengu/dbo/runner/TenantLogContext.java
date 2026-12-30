package cloud.jengu.dbo.runner;

import org.slf4j.MDC;

/**
 * Whose work this thread is doing, put where every line it logs can say so:
 * the logging context's {@code tenant} and {@code step}, for as long as the
 * work runs, and what was there before put back when it ends.
 *
 * <p>A line's author does not have to remember to name the tenant: one doing a
 * tenant's work names it whatever the line is about. A line logged by work that
 * is no tenant's carries none.
 */
public final class TenantLogContext implements AutoCloseable {

    public static final String TENANT = "tenant";
    public static final String STEP = "step";

    private final String tenantBefore;
    private final String stepBefore;

    private TenantLogContext(String tenant, String step) {
        this.tenantBefore = MDC.get(TENANT);
        this.stepBefore = MDC.get(STEP);
        put(TENANT, tenant);
        put(STEP, step);
    }

    /** The tenant, and the step when there is one, until closed. */
    public static TenantLogContext of(String tenant, String step) {
        return new TenantLogContext(tenant, step);
    }

    @Override
    public void close() {
        put(TENANT, tenantBefore);
        put(STEP, stepBefore);
    }

    private static void put(String key, String value) {
        if (value == null || value.isBlank()) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }
}
