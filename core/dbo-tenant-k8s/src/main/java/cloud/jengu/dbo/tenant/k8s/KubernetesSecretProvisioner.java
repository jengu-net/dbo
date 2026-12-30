package cloud.jengu.dbo.tenant.k8s;

import cloud.jengu.dbo.tenant.TenantDatabaseProvisioner;
import cloud.jengu.dbo.tenant.TenantSpec;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The provisioning seam, in-cluster edition: the OPERATOR
 * creates roles and databases; this provisioner only waits for the tenant's
 * Secret and builds a pool from it. Serving code stays credential-blind —
 * it receives a DataSource, and the credentials it rides are the tenant
 * role's own, never an admin's.
 *
 * <p>{@code deprovision} deletes the TenantRegistration CR; the operator's
 * finalizer executes the CR's deletion policy (Retain vs Delete). Policy
 * lives with the registration, not with the caller.
 */
public final class KubernetesSecretProvisioner implements TenantDatabaseProvisioner, AutoCloseable {

    private final KubernetesClient k8s;
    private final String namespace;
    private final long secretWaitMillis;
    private final Map<String, HikariDataSource> pools = new ConcurrentHashMap<>();
    /**
     * When each tenant was first asked for and had no Secret. Patience is
     * counted from here rather than spent blocking, so the deadline still
     * means what it meant — past it, somebody has to be told the operator is
     * not answering — while the thread that would have spent it keeps
     * bringing other tenants up.
     */
    private final Map<String, Long> awaited = new ConcurrentHashMap<>();

    public KubernetesSecretProvisioner(KubernetesClient k8s, String namespace) {
        this(k8s, namespace, 60_000);
    }

    public KubernetesSecretProvisioner(KubernetesClient k8s, String namespace, long secretWaitMillis) {
        this.k8s = k8s;
        this.namespace = namespace;
        this.secretWaitMillis = secretWaitMillis;
    }

    @Override
    public TenantDatabase provision(TenantSpec spec) {
        Secret secret = secretOrNotYet(spec.code());
        HikariDataSource pool = pools.computeIfAbsent(spec.code(), code -> {
            HikariConfig config = new HikariConfig();
            // OSGi landmine: DriverManager cannot see the driver
            // bundle's registration from this bundle's Hikari — name the class
            // so Hikari loads it through our wiring (org.postgresql imported)
            config.setDriverClassName("org.postgresql.Driver");
            config.setJdbcUrl(decode(secret, "url"));
            config.setUsername(decode(secret, "user"));
            config.setPassword(decode(secret, "password"));
            config.setMaximumPoolSize(8);
            // One held while idle: a pool otherwise keeps its maximum open
            // for a tenant nobody is using, and a node's tenants together
            // reach the database's connection limit long before its load does.
            config.setMinimumIdle(1);
            config.setPoolName("dbo-tenant-" + code);
            // Waits for a connection are the tenant's, measured under it.
            {
                cloud.jengu.dbo.tenant.PoolWaits waits = cloud.jengu.dbo.tenant.PoolWaits.of(code);
                config.setMetricsTrackerFactory((name, stats) -> new com.zaxxer.hikari.metrics.IMetricsTracker() {
                    @Override
                    public void recordConnectionAcquiredNanos(long nanos) {
                        waits.acquired(nanos, stats.getPendingThreads());
                    }

                    @Override
                    public void recordConnectionUsageMillis(long millis) {
                        waits.held(millis);
                    }

                    @Override
                    public void recordConnectionTimeout() {
                        waits.timedOut();
                    }
                });
            }
            return new HikariDataSource(config);
        });
        String clientSecret = secret.getData().containsKey("client_secret")
                ? decode(secret, "client_secret") : null;
        Secret rp = k8s.secrets().inNamespace(namespace)
                .withName("tenant-" + spec.code() + "-rp").get();
        String rpSecret = null;
        String rpClientId = null;
        java.util.List<String> rpRedirects = java.util.List.of();
        if (rp != null && rp.getData() != null && rp.getData().containsKey("client_secret")) {
            rpSecret = decode(rp, "client_secret");
            rpRedirects = java.util.List.of(decode(rp, "redirect_uris").split(","));
            // The id is the operator's to choose; reading it here is what keeps
            // the record and the Secret from disagreeing about who the RP is.
            rpClientId = rp.getData().containsKey("client_id")
                    ? decode(rp, "client_id") : null;
        }
        return new TenantDatabase(pool, clientSecret, rpClientId, rpSecret, rpRedirects);
    }

    @Override
    public void release(String tenantCode) {
        awaited.remove(tenantCode);
        HikariDataSource pool = pools.remove(tenantCode);
        if (pool != null) {
            pool.close();
        }
    }

    @Override
    public void deprovision(String tenantCode) {
        release(tenantCode);
        k8s.genericKubernetesResources(TenantK8sContract.CRD_CONTEXT)
                .inNamespace(namespace).withName(tenantCode).delete();
    }

    /**
     * The tenant's Secret, or the reason there isn't one — looked at once.
     *
     * <p>This used to poll for a minute. It is called from the bring-up of one
     * tenant on the thread that brings up all of them, so that minute was
     * every other tenant's minute too: a consumer declaring a dozen at once
     * met a queue that moved one tenant per operator round. Not finding the
     * Secret is now an answer, and the caller comes back.
     *
     * <p>The patience did not go away, it stopped being spent here. Past it,
     * this is no longer a tenant waiting for its storage but a deployment
     * whose operator is not answering, and that has to be said as a failure
     * with a name on it.
     */
    private Secret secretOrNotYet(String code) {
        String name = TenantK8sContract.secretName(code);
        Secret secret = k8s.secrets().inNamespace(namespace).withName(name).get();
        if (secret != null && secret.getData() != null
                && secret.getData().keySet().containsAll(
                        java.util.Set.of("url", "user", "password"))) {
            awaited.remove(code);
            return secret;
        }
        long since = awaited.computeIfAbsent(code, first -> System.currentTimeMillis());
        long waiting = System.currentTimeMillis() - since;
        if (waiting >= secretWaitMillis) {
            throw new IllegalStateException("tenant secret " + name + " not present within "
                    + secretWaitMillis + "ms — is the operator running?");
        }
        throw new TenantDatabaseProvisioner.NotProvisionedYet("tenant " + code
                + " is waiting for its secret " + name + " (" + waiting + "ms so far)");
    }

    private static String decode(Secret secret, String key) {
        return new String(Base64.getDecoder().decode(secret.getData().get(key)), StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        pools.values().forEach(HikariDataSource::close);
        pools.clear();
    }
}
