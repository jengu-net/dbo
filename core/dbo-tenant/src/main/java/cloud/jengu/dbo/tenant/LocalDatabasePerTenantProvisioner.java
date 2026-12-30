package cloud.jengu.dbo.tenant;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The shipped default: a DATABASE per tenant on one admin-configured
 * instance — dev/test topology equals production topology (a tenant is a
 * database). Pools ride HikariCP (embedded privately in the bundle).
 *
 * <p>The admin credentials live HERE and only here; callers receive pools.
 */
public final class LocalDatabasePerTenantProvisioner implements TenantDatabaseProvisioner, AutoCloseable {

    private static final String DUPLICATE_DATABASE = "42P04";
    /** A scheduler's pool is keyed apart from its tenant's, which is keyed by the bare code. */
    private static final String SCHEDULES = "schedules:";

    private final String adminUrl;
    private final String user;
    private final String password;
    private final Map<String, HikariDataSource> pools = new ConcurrentHashMap<>();
    private final Map<String, String> bootstrapSecrets = new ConcurrentHashMap<>();
    private final Map<String, String> rpSecrets = new ConcurrentHashMap<>();
    private volatile java.util.List<String> rpRedirectUris = java.util.List.of();
    private volatile String rpClientId;

    /**
     * The namespace every database this node makes, opens and drops is named
     * under, or null for the names every node has always used.
     */
    private final String namespace;

    /** Where how work waited for a tenant's connections is reported. */
    private final cloud.jengu.dbo.telemetry.Telemetry telemetry;

    public LocalDatabasePerTenantProvisioner(String adminUrl, String user, String password) {
        this(adminUrl, user, password, null);
    }

    /**
     * A node whose databases are named as its own, so nodes sharing one
     * server never make, open or drop each other's.
     *
     * @throws IllegalArgumentException for a namespace a database cannot be
     *         named under, said when the node is set up rather than at its
     *         first tenant
     */
    public LocalDatabasePerTenantProvisioner(String adminUrl, String user, String password,
            String namespace) {
        this(adminUrl, user, password, namespace, cloud.jengu.dbo.telemetry.Telemetry.installed());
    }

    /**
     * As above, reporting how work waited for each tenant's connections to
     * {@code telemetry} rather than to the exporter this runtime installed.
     */
    public LocalDatabasePerTenantProvisioner(String adminUrl, String user, String password,
            String namespace, cloud.jengu.dbo.telemetry.Telemetry telemetry) {
        this.telemetry = telemetry == null ? cloud.jengu.dbo.telemetry.Telemetry.none() : telemetry;
        if (namespace != null && !TenantSpec.isNamespace(namespace)) {
            throw new IllegalArgumentException("a node's databases are named under a namespace "
                    + "of a code's characters and at most " + TenantSpec.MOST_IN_A_NAMESPACE
                    + " of them, and this was '" + namespace + "'");
        }
        this.adminUrl = adminUrl;
        this.user = user;
        this.password = password;
        this.namespace = namespace;
    }

    /**
     * A step's substrate: the database, and a pool onto it.
     *
     * <p>Everything a tenant's provisioning does beyond the CREATE DATABASE is
     * deliberately absent — no schema, no bootstrap client, no secret in
     * custody. What goes into it is a durable-layer bootstrap, and the durable
     * layer migrates its own schema when something first opens it, which is
     * the only writer this database will ever have.
     */
    @Override
    public DataSource stepSubstrate(String substrate) {
        String dbName = TenantSpec.substrateDatabaseName(namespace, substrate);
        createIfAbsent(dbName, "the substrate for fleet step queues '" + substrate + "'");
        // Keyed by the DATABASE and not by the step, because several steps may
        // name one substrate and each of them asking would otherwise open a
        // pool of its own onto the same database — which is the connection
        // cost this placement decision exists to let a deployment control.
        return pools.computeIfAbsent("substrate:" + dbName, key -> {
            HikariConfig config = new HikariConfig();
            // Opened by the stream bundle's driver, for the reason the
            // substrate's own pool is: the step queue's durable layer runs
            // from that bundle, and a connection from another copy of the
            // driver is one its listener cannot unwrap.
            config.setDataSource(new cloud.jengu.dbo.stream.SubstrateConnections(
                    tenantUrl(dbName), user, password));
            // Smaller than a tenant's eight: what holds a connection here is
            // the durable layer's listener and the work it hands out, not a
            // face serving reads.
            config.setMaximumPoolSize(4);
            // Held only while used, for the reason a tenant's pool is.
            config.setMinimumIdle(1);
            config.setPoolName("dbo-step-" + dbName);
            return new HikariDataSource(config);
        });
    }

    /**
     * The tenant's database, opened by the stream bundle's driver, for the
     * reason a step's substrate is: the scheduler's durable layer runs from
     * that bundle and listens on what it is given.
     */
    @Override
    public DataSource schedules(TenantSpec spec, DataSource tenantPool) {
        String dbName = TenantSpec.databaseName(namespace, spec.code());
        return pools.computeIfAbsent(SCHEDULES + spec.code(), key -> {
            HikariConfig config = new HikariConfig();
            config.setDataSource(new cloud.jengu.dbo.stream.SubstrateConnections(
                    tenantUrl(dbName), user, password));
            // A listener held for as long as the tenant serves, and the
            // occasional poll and tick beside it.
            config.setMaximumPoolSize(3);
            config.setMinimumIdle(1);
            config.setPoolName("dbo-schedules-" + spec.code());
            return new HikariDataSource(config);
        });
    }

    @Override
    public TenantDatabase provision(TenantSpec spec) {
        String dbName = TenantSpec.databaseName(namespace, spec.code());
        createIfAbsent(dbName, "tenant '" + spec.code() + "'");
        applyTimeouts(dbName);
        DataSource pool = pools.computeIfAbsent(spec.code(), code -> {
            HikariConfig config = new HikariConfig();
            // in-container the driver resolves through OUR wiring
            // (org.postgresql imported), never DriverManager discovery
            config.setDriverClassName("org.postgresql.Driver");
            config.setJdbcUrl(tenantUrl(dbName));
            config.setUsername(user);
            config.setPassword(password);
            config.setMaximumPoolSize(8);
            // ONE HELD WHILE IDLE, not eight. A pool keeps as many idle
            // connections as its maximum unless told otherwise, and every
            // tenant on a node has one: twelve tenants nobody is using then
            // hold ninety-six connections, which is all a default server
            // allows, and the thirteenth tenant's bring-up is refused by the
            // database rather than by anything this store decided. The rest
            // are opened under load and closed again when it passes.
            config.setMinimumIdle(1);
            config.setPoolName("dbo-tenant-" + code);
            // Waits for a connection are the tenant's, measured under it.
            {
                PoolWaits waits = new PoolWaits(code, telemetry);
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
        return new TenantDatabase(pool, bootstrapSecrets.computeIfAbsent(spec.code(),
                code -> generatedSecret()),
                rpClientId,
                rpRedirectUris.isEmpty() ? null
                        : rpSecrets.computeIfAbsent(spec.code(), code -> generatedSecret()),
                rpRedirectUris.stream()
                        .map(uri -> uri.replace("{code}", spec.code())).toList());
    }

    /**
     * Bootstrap secrets this deployment already holds, by tenant code.
     *
     * <p>Seeded before provisioning, so the generator below never runs for a
     * tenant named here. That is the whole point: the secret the deployment
     * put in its own vault and the secret the authority accepts are the same
     * string, and neither side invents one the other cannot know.
     *
     * <p>Without this there is no credential path outside Kubernetes. In a
     * cluster the operator writes the secret into custody and the serving side
     * ensures the record from it; a deployment with no operator had only a
     * secret generated in memory, never written down and readable through no
     * surface — so its tenants came up guarded by a credential nobody could
     * present. A deployment that cannot authenticate to itself is one that has
     * to be run with its authority switched off, which is the configuration
     * this store tells operators not to run.
     *
     * <p>Per tenant rather than per deployment, because one secret opening
     * every tenant is not the isolation the rest of this class is for.
     */
    public void bootstrapSecrets(Map<String, String> byTenantCode) {
        bootstrapSecrets.putAll(byTenantCode);
    }

    /** Dev: redirect URIs for the per-tenant relying-party client. */
    public void rpRedirectUris(java.util.List<String> uris) {
        this.rpRedirectUris = java.util.List.copyOf(uris);
    }

    /** Dev: the client id the relying party authenticates as. */
    public void rpClientId(String clientId) {
        this.rpClientId = clientId;
    }

    /**
     * How long a caller asking for a secret waits for provisioning to produce
     * one. Generous, because it is only ever spent when the answer would
     * otherwise have been wrong.
     */
    static final java.time.Duration SECRET_WAIT = java.time.Duration.ofSeconds(10);

    /** Dev/test convenience: the generated relying-party client secret. */
    public String rpClientSecret(String tenantCode) {
        return awaitSecret(rpSecrets, tenantCode, "relying-party", SECRET_WAIT);
    }

    /** Dev/test convenience: the generated bootstrap-client secret (§13). */
    public String bootstrapClientSecret(String tenantCode) {
        return awaitSecret(bootstrapSecrets, tenantCode, "bootstrap", SECRET_WAIT);
    }

    /**
     * Waits for the secret, then refuses to invent one.
     *
     * <p>Both of these used to answer {@code null} for a tenant whose
     * provisioning had not finished, and a scan returning is not provisioning
     * having finished. The null then travelled — into {@code URLEncoder.encode},
     * which reports a null string rather than a missing tenant, so the
     * diagnosis arrived two frames from the cause and named neither the tenant
     * nor the reason.
     *
     * <p>So: wait for the condition rather than for the call, and if it never
     * arrives, say which tenant and which secret. A caller cannot do anything
     * useful with a null here — every one of them is about to put it in a
     * request.
     */
    private static String awaitSecret(java.util.Map<String, String> secrets, String tenantCode,
            String which, java.time.Duration wait) {
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            String secret = secrets.get(tenantCode);
            if (secret != null) {
                return secret;
            }
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException("tenant '" + tenantCode + "' has no " + which
                        + " secret after " + wait.toMillis() + "ms: it has not been provisioned"
                        + " (a scan that returned is not provisioning that finished)");
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted waiting for tenant '"
                        + tenantCode + "' to be provisioned", interrupted);
            }
        }
    }

    /**
     * As above, with the caller's own deadline — for a caller that would rather
     * be told quickly than wait the default out.
     */
    public String bootstrapClientSecret(String tenantCode, java.time.Duration wait) {
        return awaitSecret(bootstrapSecrets, tenantCode, "bootstrap", wait);
    }

    /**
     * DriverManager discovery is boot-classloader-blind inside OSGi — the
     * driver bundle's classes are invisible to it. Ask the driver directly
     * through this bundle's own wiring instead — a landmine hit twice: once
     * in the serving distribution, once in an embedded host container.
     */
    private Connection adminConnection() throws SQLException {
        java.util.Properties props = new java.util.Properties();
        if (user != null) {
            props.setProperty("user", user);
        }
        if (password != null) {
            props.setProperty("password", password);
        }
        java.sql.Driver driver = new org.postgresql.Driver();
        Connection connection = driver.connect(adminUrl, props);
        if (connection == null) {
            throw new SQLException("driver refused url " + adminUrl);
        }
        return connection;
    }

    private static String generatedSecret() {
        byte[] bytes = new byte[24];
        new java.security.SecureRandom().nextBytes(bytes);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** Closes the pool WITHOUT dropping data — spec retraction, not erasure. */
    @Override
    public void release(String tenantCode) {
        for (String key : java.util.List.of(tenantCode, SCHEDULES + tenantCode)) {
            HikariDataSource pool = pools.remove(key);
            if (pool != null) {
                pool.close();
            }
        }
    }

    @Override
    public void deprovision(String tenantCode) {
        release(tenantCode);
        // Checked against what a code IS, rather than a second, narrower idea
        // of one. This used to demand no hyphen and at most sixteen
        // characters, while a spec accepts a hyphen and a hundred and
        // twenty-eight — so a tenant with an ordinary name could be
        // provisioned and never dropped, and erasure-by-drop failed on the
        // codes most tenants actually have.
        if (!TenantSpec.isCode(tenantCode)) {
            throw new IllegalArgumentException("invalid tenant code: " + tenantCode);
        }
        String dbName = TenantSpec.databaseName(namespace, tenantCode);
        try (Connection c = adminConnection();
             PreparedStatement ps = c.prepareStatement(
                     "DROP DATABASE IF EXISTS " + dbName + " WITH (FORCE)")) {
            ps.execute();
        } catch (SQLException e) {
            throw new IllegalStateException("deprovision failed for " + tenantCode, e);
        }
    }

    /**
     * Worst-case feed delay becomes the timeout, by construction —
     * idle-in-transaction and runaway transactions are capped per tenant
     * database; the admin role is exempted (fidelity restores may run long).
     */
    private void applyTimeouts(String dbName) {
        try (Connection c = adminConnection()) {
            // The server knows its own version, so it is asked once rather
            // than probed by a statement whose failure it logs:
            // transaction_timeout arrived in PG17, and an embedding host on
            // PG16 was collecting an "unrecognized configuration parameter"
            // ERROR per tenant per boot for a condition the code handles.
            if (transactionTimeoutSupported == null) {
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT 1 FROM pg_settings WHERE name = 'transaction_timeout'");
                     java.sql.ResultSet rs = ps.executeQuery()) {
                    transactionTimeoutSupported = rs.next();
                }
            }
            java.util.List<String> ddls = new java.util.ArrayList<>(java.util.List.of(
                    "ALTER DATABASE " + dbName + " SET idle_in_transaction_session_timeout = '60s'"));
            if (transactionTimeoutSupported) {
                ddls.add("ALTER DATABASE " + dbName + " SET transaction_timeout = '300s'");
                // The ROLE setting is role-global, not per tenant: every
                // tenant was re-applying one row, so N concurrent bring-ups
                // meant N writers on ONE catalogue tuple. Applied once per
                // process instead — the same end state, without the crowd.
                if (ROLE_TIMEOUT_APPLIED.compareAndSet(false, true)) {
                    ddls.add("ALTER ROLE " + quoteIdent(user) + " SET transaction_timeout = '0'");
                }
            }
            for (String ddl : ddls) {
                applyWithRetry(c, ddl);
            }
            pinLogDiscipline(c, dbName);
        } catch (SQLException e) {
            throw new IllegalStateException("timeout settings failed for " + dbName, e);
        }
    }

    /**
     * The database is told not to write a statement's parameters down —
     * where this store is allowed to tell it.
     *
     * <p>Personal data passes through this database in the clear, in flight;
     * the one way it could land is the server logging a statement's
     * parameters. Pinned before the pool opens, so every session the store
     * ever holds on it sees the pin.
     *
     * <p><b>A server that refuses is not a tenant that fails.</b> The setting
     * is superuser-only, and a managed Postgres does not hand this store
     * superuser — so the pin rode in the timeout DDL list until a deployment
     * on an ordinary role could not mount a single tenant, over a refusal
     * reported as "timeout settings failed" because that is the list it was
     * in. Where it cannot be pinned it is checked instead, at every bring-up,
     * against what the sessions will actually see: an isolated tenant refuses
     * a database that would write its people down and any other is told. That
     * is the decision, and it is taken there rather than here, because here
     * the only thing known is what this role may change.
     *
     * <p>Its own message either way. A pin that fails when the server said it
     * could be set is a surprise worth stopping for, and worth stopping for
     * under a name that mentions logging.
     */
    private static void pinLogDiscipline(Connection c, String dbName) {
        try {
            if (!LogDiscipline.pinnable(c)) {
                return;
            }
            for (String ddl : LogDiscipline.pins(dbName)) {
                applyWithRetry(c, ddl);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "the log-parameter pin failed on " + dbName + ", on a server that said it "
                            + "was settable — personal data passes through this database in the "
                            + "clear and the pin is what keeps the server from writing it down", e);
        }
    }

    /** Whether this server's major has transaction_timeout — asked once. */
    private volatile Boolean transactionTimeoutSupported;

    /**
     * The role-wide timeout, applied once per process.
     *
     * <p>Static rather than per provisioner: a test JVM builds several
     * provisioners against one server, and the setting they were each
     * applying is the same row for all of them.
     */
    private static final java.util.concurrent.atomic.AtomicBoolean ROLE_TIMEOUT_APPLIED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * One settings DDL, retried through a concurrent catalogue write.
     *
     * <p>{@code ALTER DATABASE/ROLE ... SET} rewrites a row in
     * {@code pg_db_role_setting}, and Postgres does not serialise those for
     * us: two bring-ups landing together get {@code tuple concurrently
     * updated} — an internal error, not a conflict the caller did anything
     * to cause. It is transient by construction, so it is retried rather
     * than failing a tenant's bring-up over a race between two tenants.
     *
     * <p>Matched on the message because the SQLState is the catch-all
     * {@code XX000}: gating on that alone would swallow unrelated internal
     * errors, which is how a real fault becomes an infinite retry.
     */
    private static void applyWithRetry(java.sql.Connection c, String ddl) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try (PreparedStatement ps = c.prepareStatement(ddl)) {
                ps.execute();
                return;
            } catch (SQLException e) {
                if ("42704".equals(e.getSQLState())) {
                    // the backstop for anything a major does not recognise —
                    // a missing timeout is never a bring-up failure
                    return;
                }
                boolean raced = String.valueOf(e.getMessage()).contains("tuple concurrently updated");
                if (!raced || attempt >= 5) {
                    throw e;
                }
                try {
                    Thread.sleep(20L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private static String quoteIdent(String ident) {
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }

    /**
     * The database, made once, for whoever is asking.
     *
     * <p>Asked before created: Postgres has no CREATE DATABASE IF NOT EXISTS
     * in any version, and it logs an ERROR whenever it raises one, whether or
     * not the client catches it — so the catch-and-attach path, correct as it
     * is, put "database already exists" into the server log on every boot
     * after the first. The common re-attach now asks and skips; two
     * provisioners racing still land on 42P04, which the handler below
     * absorbs — the catch is what makes this correct, the guard only makes it
     * quiet.
     *
     * <p>{@code whose} is only for the failure message, and it is a parameter
     * because the two callers are not the same kind of thing: one is a
     * tenant's storage and the other is a queue's, and a reader of the
     * exception has to be told which.
     */
    private void createIfAbsent(String dbName, String whose) {
        try (Connection c = adminConnection()) {
            boolean exists;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT 1 FROM pg_database WHERE datname = ?")) {
                ps.setString(1, dbName);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    exists = rs.next();
                }
            }
            if (!exists) {
                try (PreparedStatement ps = c.prepareStatement("CREATE DATABASE " + dbName)) {
                    ps.execute();
                }
            }
        } catch (SQLException e) {
            if (!DUPLICATE_DATABASE.equals(e.getSQLState())) {
                throw new IllegalStateException("provisioning failed for " + whose, e);
            }
            // lost the race to another provisioner: attach (idempotent)
        }
    }

    private String tenantUrl(String dbName) {
        int lastSlash = adminUrl.lastIndexOf('/');
        int query = adminUrl.indexOf('?', lastSlash);
        String suffix = query < 0 ? "" : adminUrl.substring(query);
        return adminUrl.substring(0, lastSlash + 1) + dbName + suffix;
    }

    /** The tenants this provisioner has made a database for. */
    public java.util.Set<String> provisioned() {
        return java.util.Set.copyOf(pools.keySet());
    }

    @Override

    public void close() {
        pools.values().forEach(HikariDataSource::close);
        pools.clear();
    }
}
