package cloud.jengu.dbo.tenant;

import cloud.jengu.dbo.tenant.api.TenantDomain;
import cloud.jengu.dbo.tenant.api.TenantLifecycleListener;
import cloud.jengu.dbo.tenant.api.TenantObserver;
import cloud.jengu.dbo.tenant.api.TenantPoint;
import cloud.jengu.dbo.core.api.ObjectStore;
import cloud.jengu.dbo.core.api.feed.ChangeFeed;
import cloud.jengu.dbo.fhir.common.FhirStoreFacade;
import com.sun.net.httpserver.HttpServer;
import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;
import org.osgi.util.tracker.ServiceTracker;
import org.osgi.util.tracker.ServiceTrackerCustomizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Container wiring: registers the default provisioner when admin
 * config is present, REQUIRES a {@link TenantDatabaseProvisioner} service
 * (the mandatory-service design), and runs the manager — per-tenant
 * service sets appear/retract in the registry with {@code tenant=<code>}
 * properties (REQ-DBO-CONT-DYNAMIC-TENANT-SERVICES).
 *
 * Framework properties: dbo.tenant.dir, dbo.tenant.http.host/.port,
 * dbo.tenant.admin.url/.user/.password (optional — enables the default).
 * dbo.tenant.database.namespace (optional — names this node's databases as its
 * own, so nodes can share one server).
 */
public final class Activator implements BundleActivator {

    private static final Logger LOG = LoggerFactory.getLogger("dbo.server");

    private ServiceRegistration<TenantDatabaseProvisioner> defaultProvisioner;
    private ServiceTracker<TenantDatabaseProvisioner, TenantDatabaseProvisioner> tracker;
    private ServiceTracker<HttpServer, HttpServer> servers;
    private ServiceTracker<cloud.jengu.dbo.sync.ConfigSource,
            cloud.jengu.dbo.sync.ConfigSource> sources;
    /** The origins a link reaches with synchronisation on, while this node is a site. */
    private ServiceTracker<cloud.jengu.dbo.runner.transport.Origin,
            cloud.jengu.dbo.runner.transport.Origin> origins;
    /** What answers its origin's calls at a place, as a host registers each kind it answers. */
    private ServiceTracker<cloud.jengu.dbo.runner.transport.Calls.Answerer,
            cloud.jengu.dbo.runner.transport.Calls.Answerer> answerers;

    /** The two the manager cannot be built without, as each arrives. */
    private volatile TenantDatabaseProvisioner provisioner;
    private volatile HttpServer sharedServer;
    private volatile cloud.jengu.dbo.sync.ConfigSource declarations;

    /**
     * Whether a host is going to hand this container a server to mount on.
     *
     * <p>Said by the deployment rather than discovered, because the absence of
     * a service and the absence of a service YET are the same thing to a
     * tracker. Unset, this container binds its own port exactly as it always
     * has and a server registered later is not taken up — which is the
     * serving distribution, untouched. Set, the container waits for one, the
     * way it already waits for a provisioner.
     */
    private boolean expectsAServer;

    /**
     * Whether a host is going to say where the declarations are read from.
     *
     * <p>Said rather than discovered, on the same reason as the server above:
     * a tracker cannot tell a service that is absent from one that has not
     * arrived. Unset, this container reads the watched directory exactly as
     * it always has.
     */
    private boolean expectsASource;
    private LocalDatabasePerTenantProvisioner localProvisioner;
    private TenantRuntimeManager manager;
    private ServiceTracker<TenantLifecycleListener, TenantLifecycleListener> lifecycle;
    private ServiceTracker<TenantObserver, TenantObserver> observers;
    private ServiceTracker<cloud.jengu.dbo.work.ContactListener,
            cloud.jengu.dbo.work.ContactListener> contactListeners;
    private java.util.concurrent.ScheduledExecutorService contactTimers;
    private ServiceRegistration<cloud.jengu.dbo.work.RunInitiator> initiator;
    private ServiceTracker<cloud.jengu.dbo.runner.transport.StreamCarrier,
            cloud.jengu.dbo.runner.transport.StreamCarrier> carriers;

    /** What this node is called in every contact event it sends. */
    static final String NODE_NAME = "dbo.node.name";
    private ServiceTracker<cloud.jengu.dbo.auth.LoginPage, cloud.jengu.dbo.auth.LoginPage> pages;
    private ServiceTracker<cloud.jengu.dbo.auth.UserClaims, cloud.jengu.dbo.auth.UserClaims> claims;
    private ServiceTracker<cloud.jengu.dbo.runner.StepService,
            cloud.jengu.dbo.runner.StepService> performers;
    /** What each taken-up bean is withdrawn by, when its bundle goes. */
    private final Map<cloud.jengu.dbo.runner.StepService, AutoCloseable> performing =
            new ConcurrentHashMap<>();
    private final Map<String, List<ServiceRegistration<?>>> tenantRegistrations = new ConcurrentHashMap<>();

    /**
     * Set where a host holds the web tier and this container mounts on it.
     *
     * <p>Every surface a tenant offers is a context on one {@code HttpServer},
     * so a host that registers one gets all of them — the records door, the
     * tenant's own authority, provisioning, steps, maintenance, erasure,
     * content, the ops readouts — without a second implementation of any of
     * them. What the host supplies is an {@code HttpServer}; what it does
     * underneath is its own business.
     */
    static final String SHARED_SERVER = "dbo.tenant.http.shared";

    /**
     * Set where a host says what this deployment is told to serve.
     *
     * <p>The management tenant is still declared by configuration and still
     * outside whatever this names, for the reason it always was: the loop
     * that retracts tenants must not be able to retract the thing recording
     * retractions.
     */
    static final String SHARED_DECLARATIONS = "dbo.tenant.declarations.shared";

    /**
     * Where a site keeps the declaration of each tenant it serves as a place
     * of that tenant elsewhere. Set, it makes this node a site: it serves a
     * place of every origin a link registers, and of every one it kept a
     * declaration for, beside whatever the deployment declares itself.
     */
    static final String PLACES = "dbo.tenant.places";

    /** How many tenants a node brings up at once, when a deployment says. */
    static final String BRING_UP_TOGETHER = "dbo.tenant.bringup.together";

    /** How many dependency streams a node keeps in step at once. */
    static final String STREAMS_TOGETHER = "dbo.tenant.streams.together";

    /**
     * Four: more than bring-ups, because a stream holds no validator, and less
     * than the eight this was first written as, because a payload being
     * converted is held whole and eight of them met {@code OutOfMemoryError}.
     * Higher than the bring-up bound and bounded by the same thing in the end.
     */
    static final int DEFAULT_STREAMS_TOGETHER = 4;

    /**
     * Two, and the reason is heap rather than throughput: four met a real
     * {@code OutOfMemoryError} bringing eight tenants up on a JVM with more
     * heap than a serving node is given.
     */
    static final int DEFAULT_BROUGHT_UP_TOGETHER = 2;

    /**
     * The declared bound, or the default when a deployment said nothing — or
     * said something that is not a number of tenants.
     *
     * <p>A mistyped tuning knob does not stop a deployment serving. It says
     * what it ignored and carries on, because refusing to boot over a number
     * somebody fat-fingered would take every tenant down for a setting whose
     * whole job is to make them come up faster.
     */
    static int broughtUpTogether(String declared, int fallback) {
        return atOnce(declared, fallback, BRING_UP_TOGETHER);
    }

    static int atOnce(String declared, int fallback, String named) {
        if (declared == null || declared.isBlank()) {
            return fallback;
        }
        try {
            int together = Integer.parseInt(declared.trim());
            if (together < 1) {
                LOG.warn("{}={} is not a count; using {} at a time", named, declared, fallback);
                return fallback;
            }
            return together;
        } catch (NumberFormatException notANumber) {
            LOG.warn("{}={} is not a number; using {} at a time", named, declared, fallback);
            return fallback;
        }
    }

    /**
     * Whiteboard for the extension APIs: anything registering one is picked
     * up, and says for itself which tenants it is for.
     *
     * <p>Both kinds are here because they are one mechanism with two delivery
     * contracts. A {@link TenantLifecycleListener} is a callback, and gets to
     * be one because a tenant reaching a point is not a record anywhere — so
     * there is no feed of it to read. A {@link TenantObserver} reads a feed as
     * a named consumer, because the streams it watches ARE records, and a
     * callback over them would lose everything that happened while its bundle
     * was down.
     *
     * <p>A registration missing what it needs is refused by name at
     * registration rather than ignored: a service that silently observes
     * nothing is indistinguishable from one that is working and has nothing to
     * do, which is the confusion this whole mechanism exists to remove.
     */
    private void watchExtensions(BundleContext ctx) {
        lifecycle = new ServiceTracker<>(ctx, TenantLifecycleListener.class,
                new ServiceTrackerCustomizer<>() {
                    @Override
                    public TenantLifecycleListener addingService(
                            ServiceReference<TenantLifecycleListener> ref) {
                        TenantLifecycleListener listener = ctx.getService(ref);
                        String name = String.valueOf(ref.getProperty("service.id"));
                        try {
                            manager.addLifecycleListener(
                                    TenantPoint.valueOf(String.valueOf(
                                            ref.getProperty(TenantPoint.POINT))
                                            .toUpperCase(java.util.Locale.ROOT)),
                                    (String) ref.getProperty(TenantPoint.TARGET),
                                    name, listener);
                        } catch (RuntimeException e) {
                            LOG.error("a lifecycle listener was not taken up: {}", name, e);
                        }
                        return listener;
                    }

                    @Override
                    public void modifiedService(ServiceReference<TenantLifecycleListener> ref,
                            TenantLifecycleListener listener) {
                    }

                    @Override
                    public void removedService(ServiceReference<TenantLifecycleListener> ref,
                            TenantLifecycleListener listener) {
                        // Told nothing more: a bundle restarted while tenants
                        // serve registers its listener again, and the one it
                        // left must not be told beside it.
                        TenantRuntimeManager serving = manager;
                        if (serving != null) {
                            serving.removeLifecycleListener(listener);
                        }
                        ctx.ungetService(ref);
                    }
                });
        lifecycle.open();
        observers = new ServiceTracker<>(ctx, TenantObserver.class,
                new ServiceTrackerCustomizer<>() {
                    @Override
                    public TenantObserver addingService(ServiceReference<TenantObserver> ref) {
                        TenantObserver observer = ctx.getService(ref);
                        String name = String.valueOf(ref.getProperty("service.id"));
                        try {
                            manager.addObserver(
                                    TenantDomain.ofSpelling(String.valueOf(
                                            ref.getProperty(TenantDomain.DOMAIN))),
                                    (String) ref.getProperty(TenantDomain.CONSUMER),
                                    (String) ref.getProperty(TenantPoint.TARGET),
                                    name, observer);
                        } catch (RuntimeException e) {
                            LOG.error("an observer was not taken up: {}", name, e);
                        }
                        return observer;
                    }

                    @Override
                    public void modifiedService(ServiceReference<TenantObserver> ref,
                            TenantObserver observer) {
                    }

                    @Override
                    public void removedService(ServiceReference<TenantObserver> ref,
                            TenantObserver observer) {
                        ctx.ungetService(ref);
                    }
                });
        observers.open();
        // A contact listener is refused when it is taken up if it declares no
        // silence, by name: there is no default for it to fall back on, and a
        // listener that was quietly never told anything would look exactly
        // like one whose workers never went quiet.
        contactListeners = new ServiceTracker<>(ctx, cloud.jengu.dbo.work.ContactListener.class,
                new ServiceTrackerCustomizer<>() {
                    @Override
                    public cloud.jengu.dbo.work.ContactListener addingService(
                            ServiceReference<cloud.jengu.dbo.work.ContactListener> ref) {
                        cloud.jengu.dbo.work.ContactListener listener = ctx.getService(ref);
                        try {
                            manager.contacts().listen(listener);
                        } catch (IllegalArgumentException refused) {
                            LOG.error("a contact listener was refused: {}",
                                    refused.getMessage());
                            ctx.ungetService(ref);
                            return null;
                        }
                        return listener;
                    }

                    @Override
                    public void modifiedService(
                            ServiceReference<cloud.jengu.dbo.work.ContactListener> ref,
                            cloud.jengu.dbo.work.ContactListener listener) {
                    }

                    @Override
                    public void removedService(
                            ServiceReference<cloud.jengu.dbo.work.ContactListener> ref,
                            cloud.jengu.dbo.work.ContactListener listener) {
                        TenantRuntimeManager held = manager;
                        if (held != null) {
                            held.contacts().forget(listener);
                        }
                        ctx.ungetService(ref);
                    }
                });
        contactListeners.open();
        // A carrier a host registered for the stream protocol: every tenant's
        // door opens on it too, and closes when it goes.
        carriers = new ServiceTracker<>(ctx, cloud.jengu.dbo.runner.transport.StreamCarrier.class,
                new ServiceTrackerCustomizer<>() {
                    @Override
                    public cloud.jengu.dbo.runner.transport.StreamCarrier addingService(
                            ServiceReference<cloud.jengu.dbo.runner.transport.StreamCarrier> ref) {
                        cloud.jengu.dbo.runner.transport.StreamCarrier carrier =
                                ctx.getService(ref);
                        manager.carrying(carrier);
                        return carrier;
                    }

                    @Override
                    public void modifiedService(
                            ServiceReference<cloud.jengu.dbo.runner.transport.StreamCarrier> ref,
                            cloud.jengu.dbo.runner.transport.StreamCarrier carrier) {
                    }

                    @Override
                    public void removedService(
                            ServiceReference<cloud.jengu.dbo.runner.transport.StreamCarrier> ref,
                            cloud.jengu.dbo.runner.transport.StreamCarrier carrier) {
                        TenantRuntimeManager held = manager;
                        if (held != null) {
                            held.notCarrying(carrier);
                        }
                        ctx.ungetService(ref);
                    }
                });
        carriers.open();
        // The application's sign-in page, the highest-ranked when there are
        // several, looked up as each page is drawn: one arriving or going
        // while tenants serve is taken up without anything being told.
        pages = new ServiceTracker<>(ctx, cloud.jengu.dbo.auth.LoginPage.class, null);
        pages.open();
        manager.loginPage(() -> {
            cloud.jengu.dbo.auth.LoginPage page = pages.getService();
            return page != null ? page : cloud.jengu.dbo.auth.LoginPage.BARE;
        });
        // What the application adds to a person's claims, looked up at each
        // minting the same way.
        claims = new ServiceTracker<>(ctx, cloud.jengu.dbo.auth.UserClaims.class, null);
        claims.open();
        String claimsMaxBytes = ctx.getProperty("dbo.tenant.auth.claims.max.bytes");
        manager.userClaims(claims::getService,
                claimsMaxBytes == null ? 4096 : Integer.parseInt(claimsMaxBytes));
        // THE SAME WHITEBOARD, AND NOW THE SAME INTERFACE. A step is a
        // StepService whichever level declared it: the runner's own activator
        // watches this too and polls tenant lanes for the steps a TENANT
        // declared, and this takes up the ones the DEPLOYMENT declared. A step
        // code belongs to one level, so exactly one of them ever has work for a
        // given bean and neither has to be told which.
        performers = new ServiceTracker<>(ctx, cloud.jengu.dbo.runner.StepService.class,
                new ServiceTrackerCustomizer<>() {
                    @Override
                    public cloud.jengu.dbo.runner.StepService addingService(
                            ServiceReference<cloud.jengu.dbo.runner.StepService> ref) {
                        cloud.jengu.dbo.runner.StepService bean = ctx.getService(ref);
                        if (ref.getProperty(
                                cloud.jengu.dbo.runner.StepService.FOR_THE_FLEET) == null) {
                            // A TENANT'S, and the runner's to poll for. The
                            // same interface serves both levels, so this takes
                            // up only what an assembly marked as the
                            // deployment's — otherwise every tenant-level bean
                            // in the container would be held here waiting for a
                            // declaration that is never coming.
                            ctx.ungetService(ref);
                            return null;
                        }
                        try {
                            performing.put(bean, manager.performing(bean, executorOn(ref)));
                        } catch (RuntimeException e) {
                            // At DEBUG, not ERROR. Most StepService beans in a
                            // container are a tenant's and the runner's to
                            // offer work to, so refusing one here is the
                            // ordinary case rather than a fault; a bean no
                            // level declares is named by awaitingDeclaration().
                            LOG.debug("not a step this deployment performs: step={}",
                                    bean.step(), e);
                        }
                        return bean;
                    }

                    @Override
                    public void modifiedService(
                            ServiceReference<cloud.jengu.dbo.runner.StepService> ref,
                            cloud.jengu.dbo.runner.StepService bean) {
                    }

                    @Override
                    public void removedService(
                            ServiceReference<cloud.jengu.dbo.runner.StepService> ref,
                            cloud.jengu.dbo.runner.StepService bean) {
                        AutoCloseable held = performing.remove(bean);
                        if (held != null) {
                            try {
                                held.close();
                            } catch (Exception letGo) {
                                // Withdrawing. Nothing left to tell.
                            }
                        }
                        ctx.ungetService(ref);
                    }
                });
        performers.open();
    }

    /**
     * Who the runs this bean closes are recorded as.
     *
     * <p>Read from the service's own properties, so an application says it
     * once where it registers the bean rather than implementing another
     * method for it. Absent, the step code stands in: a run has to name an
     * executor, and a deployment that never said what it performs as is
     * better recorded under the step than under nothing.
     */
    private static cloud.jengu.dbo.work.Executor executorOn(
            ServiceReference<cloud.jengu.dbo.runner.StepService> ref) {
        Object name = ref.getProperty("dbo.executor.name");
        Object version = ref.getProperty("dbo.executor.version");
        Object provider = ref.getProperty("dbo.executor.provider");
        return new cloud.jengu.dbo.work.Executor(
                name == null ? "fleet" : String.valueOf(name),
                version == null ? "1" : String.valueOf(version),
                provider == null ? "unnamed" : String.valueOf(provider),
                cloud.jengu.dbo.work.Scope.BASELINE);
    }

    @Override
    public void start(BundleContext ctx) {
        // The posture, not just the fact of starting. Every field here is
        // something that silently differs between two deployments that look
        // identical, and each has at some point been the answer to "why is
        // this box behaving differently from that one".
        LOG.info("starting: component=dbo-server version={} jdk={} os={} "
                + "provisioner={} authority={} bind={}:{} specs={}",
                version(), Runtime.version(),
                System.getProperty("os.name") + " " + System.getProperty("os.arch"),
                ctx.getProperty("dbo.tenant.k8s.namespace") != null
                        ? "kubernetes-secrets" : "local-database-per-tenant",
                ctx.getProperty("dbo.tenant.auth.kek") != null ? "enabled" : "DISABLED",
                Boolean.parseBoolean(ctx.getProperty(SHARED_SERVER))
                        ? ctx.getProperty("dbo.tenant.http.host") + " (a host's server)"
                        : ctx.getProperty("dbo.tenant.http.host"),
                ctx.getProperty("dbo.tenant.http.port"),
                ctx.getProperty("dbo.tenant.dir"));
        String adminUrl = ctx.getProperty("dbo.tenant.admin.url");
        if (adminUrl != null) {
            localProvisioner = new LocalDatabasePerTenantProvisioner(adminUrl,
                    ctx.getProperty("dbo.tenant.admin.user"),
                    ctx.getProperty("dbo.tenant.admin.password"),
                    ctx.getProperty("dbo.tenant.database.namespace"));
            // Custody, where there is no operator to hold it: the secrets
            // this deployment already decided on, so the tenant's bootstrap
            // client is one somebody can actually present.
            localProvisioner.bootstrapSecrets(
                    parseSecretMap(ctx.getProperty("dbo.tenant.bootstrap.secrets")));
            String rpRedirects = ctx.getProperty("dbo.tenant.rp.redirect.uris");
            if (rpRedirects != null && !rpRedirects.isBlank()) {
                // embedded/local RP custody: {code}
                // resolves per tenant at provision time
                localProvisioner.rpRedirectUris(java.util.List.of(rpRedirects.split(",")));
                localProvisioner.rpClientId(ctx.getProperty("dbo.tenant.rp.client.id"));
            }
            defaultProvisioner = ctx.registerService(TenantDatabaseProvisioner.class,
                    localProvisioner, null);
        }
        expectsAServer = Boolean.parseBoolean(ctx.getProperty(SHARED_SERVER));
        expectsASource = Boolean.parseBoolean(ctx.getProperty(SHARED_DECLARATIONS));
        if (expectsASource) {
            sources = new ServiceTracker<>(ctx, cloud.jengu.dbo.sync.ConfigSource.class,
                    new ServiceTrackerCustomizer<>() {
                        @Override
                        public cloud.jengu.dbo.sync.ConfigSource addingService(
                                ServiceReference<cloud.jengu.dbo.sync.ConfigSource> ref) {
                            cloud.jengu.dbo.sync.ConfigSource source = ctx.getService(ref);
                            declarations = source;
                            startWhenBothArrive(ctx);
                            return source;
                        }

                        @Override
                        public void modifiedService(
                                ServiceReference<cloud.jengu.dbo.sync.ConfigSource> ref,
                                cloud.jengu.dbo.sync.ConfigSource source) {
                        }

                        @Override
                        public void removedService(
                                ServiceReference<cloud.jengu.dbo.sync.ConfigSource> ref,
                                cloud.jengu.dbo.sync.ConfigSource source) {
                            // Left in place on purpose. Withdrawing it would
                            // drop this node back to reading a directory that
                            // declares nothing, and the next sweep would
                            // retract every tenant — a service going away is
                            // not a deployment saying it serves nobody.
                        }
                    });
            sources.open();
        }
        if (expectsAServer) {
            servers = new ServiceTracker<>(ctx, HttpServer.class,
                    new ServiceTrackerCustomizer<>() {
                        @Override
                        public HttpServer addingService(ServiceReference<HttpServer> ref) {
                            HttpServer server = ctx.getService(ref);
                            sharedServer = server;
                            startWhenBothArrive(ctx);
                            return server;
                        }

                        @Override
                        public void modifiedService(ServiceReference<HttpServer> ref,
                                HttpServer server) {
                        }

                        @Override
                        public void removedService(ServiceReference<HttpServer> ref,
                                HttpServer server) {
                            // The manager holds it for its life. A host taking
                            // its web tier away mid-flight is a host shutting
                            // down, and this container goes with it.
                        }
                    });
            servers.open();
        }
        tracker = new ServiceTracker<>(ctx, TenantDatabaseProvisioner.class,
                new ServiceTrackerCustomizer<>() {
                    @Override
                    public TenantDatabaseProvisioner addingService(
                            ServiceReference<TenantDatabaseProvisioner> ref) {
                        TenantDatabaseProvisioner arrived = ctx.getService(ref);
                        provisioner = arrived;
                        startWhenBothArrive(ctx);
                        return arrived;
                    }

                    @Override
                    public void modifiedService(ServiceReference<TenantDatabaseProvisioner> ref,
                            TenantDatabaseProvisioner s) {
                    }

                    @Override
                    public void removedService(ServiceReference<TenantDatabaseProvisioner> ref,
                            TenantDatabaseProvisioner s) {
                    }
                });
        tracker.open();
    }

    /**
     * Starts once everything the manager cannot be built without is here.
     *
     * <p>More than one mandatory service, when a host holds the web tier or
     * says where the declarations are, and they arrive in whichever order the
     * framework registers them. Whichever is last starts the manager; the
     * others do nothing and say nothing, because a container waiting for a
     * service it was told to expect is not in trouble.
     */
    private synchronized void startWhenBothArrive(BundleContext ctx) {
        if (provisioner == null || (expectsAServer && sharedServer == null)
                || (expectsASource && declarations == null)) {
            return;
        }
        startManager(ctx, provisioner);
    }

    /**
     * The versions the registry holds right now (R6).
     *
     * <p>Asked at every bring-up rather than captured once, because face
     * bundles come and go: a version installed after the manager started is
     * served by the next scan, and one uninstalled stops being served without
     * anything having to be told. The classpath fallback the plain
     * constructors use would answer "none" here — a bundle's own loader sees
     * no other bundle's providers — so the container never takes it.
     */
    private static cloud.jengu.dbo.fhir.common.FhirVersions registered(BundleContext ctx) {
        cloud.jengu.dbo.fhir.common.FhirVersions live = fromRegistry(ctx);
        if (!Boolean.parseBoolean(ctx.getProperty("dbo.face.watch"))) {
            return live;
        }
        // Gated on purpose: the check costs a volatile read per call and
        // a stack walk per hand-out, and what it catches is a deployment fault
        // rather than a daily one — a tenant still being served by a face
        // bundle nobody can see any more. Worth paying for while a container's
        // dynamics are being changed.
        cloud.jengu.dbo.fhir.common.WatchedVersions watched =
                new cloud.jengu.dbo.fhir.common.WatchedVersions(live);
        new ServiceTracker<cloud.jengu.dbo.fhir.common.FhirVersion,
                cloud.jengu.dbo.fhir.common.FhirVersion>(ctx,
                cloud.jengu.dbo.fhir.common.FhirVersion.class, null) {
            @Override
            public void removedService(
                    ServiceReference<cloud.jengu.dbo.fhir.common.FhirVersion> ref,
                    cloud.jengu.dbo.fhir.common.FhirVersion version) {
                Object code = ref.getProperty("fhir.version");
                if (code != null) {
                    watched.withdrawn(code.toString());
                }
                super.removedService(ref, version);
            }
        }.open();
        return watched;
    }

    private static cloud.jengu.dbo.fhir.common.FhirVersions fromRegistry(BundleContext ctx) {
        return new cloud.jengu.dbo.fhir.common.FhirVersions() {
            @Override
            public java.util.Optional<cloud.jengu.dbo.fhir.common.FhirVersion> byCode(String code) {
                return installed().stream().filter(v -> v.code().equals(code)).findFirst();
            }

            @Override
            public java.util.Set<String> codes() {
                return installed().stream()
                        .map(cloud.jengu.dbo.fhir.common.FhirVersion::code)
                        .collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
            }

            private java.util.List<cloud.jengu.dbo.fhir.common.FhirVersion> installed() {
                try {
                    java.util.List<cloud.jengu.dbo.fhir.common.FhirVersion> found =
                            new java.util.ArrayList<>();
                    for (ServiceReference<cloud.jengu.dbo.fhir.common.FhirVersion> ref
                            : ctx.getServiceReferences(
                                    cloud.jengu.dbo.fhir.common.FhirVersion.class, null)) {
                        cloud.jengu.dbo.fhir.common.FhirVersion version = ctx.getService(ref);
                        if (version != null) {
                            found.add(version);
                        }
                    }
                    return found;
                } catch (org.osgi.framework.InvalidSyntaxException e) {
                    throw new IllegalStateException("no filter was given, so none can be invalid", e);
                }
            }
        };
    }

    /**
     * The step catalogue as the registry sees it — same rule as the
     * versions above: a module contributes its steps by being installed, so a
     * catalogue bundle started later is seen by the next scan, and the
     * classpath fallback (which sees no other bundle's providers) is never
     * taken in the container.
     */
    private static cloud.jengu.dbo.core.process.Steps stepsFromRegistry(BundleContext ctx) {
        return new cloud.jengu.dbo.core.process.Steps() {
            @Override
            public java.util.Optional<cloud.jengu.dbo.core.process.StepDeclaration> byId(
                    String id) {
                return contributed().byId(id);
            }

            @Override
            public java.util.Set<String> ids() {
                return contributed().ids();
            }

            private cloud.jengu.dbo.core.process.Steps contributed() {
                java.util.List<cloud.jengu.dbo.core.process.StepDeclaration> found =
                        new java.util.ArrayList<>();
                try {
                    for (ServiceReference<cloud.jengu.dbo.core.process.Steps.Catalogue> ref
                            : ctx.getServiceReferences(
                                    cloud.jengu.dbo.core.process.Steps.Catalogue.class, null)) {
                        cloud.jengu.dbo.core.process.Steps.Catalogue catalogue =
                                ctx.getService(ref);
                        if (catalogue != null) {
                            found.addAll(catalogue.steps());
                        }
                    }
                } catch (org.osgi.framework.InvalidSyntaxException e) {
                    throw new IllegalStateException(
                            "no filter was given, so none can be invalid", e);
                }
                return cloud.jengu.dbo.core.process.Steps.of(
                        found.toArray(new cloud.jengu.dbo.core.process.StepDeclaration[0]));
            }
        };
    }

    /** "tara=secret1,eeid=secret2" — custody by broker code (§17.1). */
    private static java.util.Map<String, String> parseSecretMap(String csv) {
        if (csv == null || csv.isBlank()) {
            return java.util.Map.of();
        }
        java.util.Map<String, String> out = new java.util.HashMap<>();
        for (String pair : csv.split(",")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
            }
        }
        return java.util.Map.copyOf(out);
    }

    /** The bundle's version, or a marker when it has none. */
    private static String version() {
        Package p = Activator.class.getPackage();
        String v = p == null ? null : p.getImplementationVersion();
        return v == null ? "dev" : v;
    }

    private synchronized void startManager(BundleContext ctx, TenantDatabaseProvisioner provisioner) {
        if (manager != null) {
            return; // exactly one manager; first provisioner wins
        }
        Path dir = Path.of(ctx.getProperty("dbo.tenant.dir"));
        String host = ctx.getProperty("dbo.tenant.http.host") != null
                ? ctx.getProperty("dbo.tenant.http.host") : "127.0.0.1";
        int port = ctx.getProperty("dbo.tenant.http.port") != null
                ? Integer.parseInt(ctx.getProperty("dbo.tenant.http.port")) : 0;

        String kekB64 = ctx.getProperty("dbo.tenant.auth.kek");
        String brokerIssuer = ctx.getProperty("dbo.tenant.auth.broker.issuer");
        cloud.jengu.dbo.auth.IdentityHub.Upstream upstream = brokerIssuer == null ? null
                : new cloud.jengu.dbo.auth.IdentityHub.Upstream(brokerIssuer,
                        ctx.getProperty("dbo.tenant.auth.broker.client.id"),
                        ctx.getProperty("dbo.tenant.auth.broker.client.secret"),
                        ctx.getProperty("dbo.tenant.auth.broker.subject.strip"));
        TenantRuntimeManager.AuthorityConfig authority = kekB64 == null ? null
                : new TenantRuntimeManager.AuthorityConfig(
                        java.util.Base64.getDecoder().decode(kekB64),
                        ctx.getProperty("dbo.tenant.auth.issuer.base"),
                        upstream,
                        ctx.getProperty("dbo.tenant.auth.subject.system"),
                        parseSecretMap(ctx.getProperty("dbo.tenant.auth.broker.secrets")));
        manager = new TenantRuntimeManager(dir, provisioner, host, port,
                new TenantRuntimeManager.Listener() {
                    @Override
                    public void tenantUp(TenantRuntimeManager.TenantRuntime runtime) {
                        Hashtable<String, Object> props = new Hashtable<>();
                        props.put("tenant", runtime.spec().code());
                        props.put("fhir.version", runtime.spec().face());
                        java.util.List<ServiceRegistration<?>> regs = new java.util.ArrayList<>(List.of(
                                ctx.registerService(ObjectStore.class, runtime.engine(), props),
                                ctx.registerService(FhirStoreFacade.class, runtime.store(), props),
                                ctx.registerService(ChangeFeed.class, runtime.feed(), props),
                                // The lane a second site of this tenant needs.
                                // It is here rather than only behind
                                // /t/{code}/replication because the bundle
                                // that carries the bytes runs in this
                                // framework: reaching its own tenant's lane
                                // over loopback would mean a credential in
                                // ConfigAdmin to re-enter a process it never
                                // left, and assembling its own would give one
                                // peer two sets of cursors. So it takes the
                                // captured instance off the whiteboard, the
                                // way it already takes the store.
                                ctx.registerService(cloud.jengu.dbo.sync.Lanes.class,
                                        runtime.replication(), props),
                                // The questions a product asks this tenant.
                                //
                                // Beside the store rather than instead of it:
                                // the store is what the engine's own callers
                                // need and this is what somebody building a
                                // screen needs, and handing the second an
                                // engine handle is how a worklist ends up
                                // composing criteria. Registered here because
                                // a vocabulary reachable only by whoever can
                                // already reach the engine is a vocabulary for
                                // nobody: a bundle beside this one takes it
                                // off the whiteboard, and so does a host that
                                // embedded the framework.
                                ctx.registerService(cloud.jengu.dbo.asking.Asking.class,
                                        cloud.jengu.dbo.asking.Asking.at(runtime.engine()),
                                        props)));
                        // What stands of the tenant's register, for an
                        // application beside the store that adapts what it
                        // does to it, and is told when it changes.
                        regs.add(ctx.registerService(
                                cloud.jengu.dbo.tenant.api.RegisterStanding.class,
                                manager.registerStanding(runtime.spec().code()), props));
                        // What a place holds, for an application on it: a
                        // place's node holds no deployment token to read it
                        // from the node's row.
                        manager.placeHoldings(runtime.spec().code()).ifPresent(holdings ->
                                regs.add(ctx.registerService(
                                        cloud.jengu.dbo.tenant.api.PlaceHoldings.class,
                                        holdings, props)));
                        // The tenant's content, as the instance its door holds:
                        // held to the same kinds, asked the same purpose and
                        // on the same trail, because it is the same object
                        // rather than a second path kept in step with it.
                        regs.add(ctx.registerService(cloud.jengu.dbo.core.api.BlobStore.class,
                                runtime.blobs(), props));
                        // The tenant's verbs, for a host that carries them
                        // over a transport of its own.
                        manager.verbs(runtime.spec().code()).ifPresent(verbs -> regs.add(
                                ctx.registerService(
                                        cloud.jengu.dbo.runner.transport.LaneVerbService.class,
                                        verbs, props)));
                        // The calls it makes to its places, for a host whose
                        // people ask one of them a short question.
                        manager.calls(runtime.spec().code()).ifPresent(calls -> regs.add(
                                ctx.registerService(
                                        cloud.jengu.dbo.runner.transport.PlaceCalls.class,
                                        calls, props)));
                        if (runtime.authority() != null) {
                            // Who is asking, as this tenant answers it. Only
                            // this tenant's own keys verify its own tokens, so
                            // a cross-tenant credential is indistinguishable
                            // from garbage — which is the property a host
                            // embedding this framework gets by taking the
                            // authority off the whiteboard, and the one it
                            // loses the moment it verifies somebody else's
                            // word about these records instead.
                            //
                            // Registered on the same terms as everything else
                            // here: it appears when the tenant serves and is
                            // retracted when it stops, so a host holding one
                            // for a tenant that has gone is holding a
                            // reference the registry has already withdrawn.
                            regs.add(ctx.registerService(
                                    cloud.jengu.dbo.auth.TenantAuthority.class,
                                    runtime.authority(), props));
                        }
                        if (runtime.engine() instanceof cloud.jengu.dbo.policy.PolicyObjectStore p) {
                            // §15.1: module engines contribute custom audit
                            // events through this per-tenant recorder surface
                            regs.add(ctx.registerService(
                                    cloud.jengu.dbo.policy.PolicyObjectStore.class, p, props));
                        }
                        tenantRegistrations.put(runtime.spec().code(), regs);
                    }

                    @Override
                    public void tenantDown(String code) {
                        List<ServiceRegistration<?>> registrations = tenantRegistrations.remove(code);
                        if (registrations != null) {
                            registrations.forEach(ServiceRegistration::unregister);
                        }
                    }
                }, authority, registered(ctx), stepsFromRegistry(ctx), sharedServer);
        // The tenant this deployment's own history lives in, brought up
        // before anything else and declared by configuration rather than by a
        // file in the watched directory. A deployment whose management tenant
        // will not come up serves nothing — the one failure with nowhere to be
        // recorded, so it goes to the log and stops the start.
        // THE DEPLOYMENT'S VAULT, where its tenants' secrets are unwrapped.
        // Logged in as this store's own workload: Kubernetes auth where a
        // role is named, a token file otherwise.
        String vaultAddress = ctx.getProperty("dbo.vault.address");
        if (vaultAddress != null && !vaultAddress.isBlank()) {
            java.net.URI address = java.net.URI.create(vaultAddress);
            String role = ctx.getProperty("dbo.vault.kubernetes.role");
            java.util.function.Supplier<String> token = role != null && !role.isBlank()
                    ? VaultTransit.kubernetes(address,
                            ctx.getProperty("dbo.vault.kubernetes.mount"), role,
                            Path.of(java.util.Objects.requireNonNullElse(
                                    ctx.getProperty("dbo.vault.kubernetes.jwt"),
                                    "/var/run/secrets/kubernetes.io/serviceaccount/token")))
                    : VaultTransit.tokenFile(Path.of(java.util.Objects.requireNonNullElse(
                            ctx.getProperty("dbo.vault.token.file"),
                            System.getProperty("user.home") + "/.vault-token")));
            manager.vault(new VaultTransit(address, ctx.getProperty("dbo.vault.transit"),
                    token));
        }
        // How long a working key its owner holds is trusted unwrapped: the
        // longest a revoked key leaves a tenant serving.
        String recheck = ctx.getProperty("dbo.tenant.workingkey.recheck");
        if (recheck != null && !recheck.isBlank()) {
            manager.workingKeyRecheck(java.time.Duration.parse(recheck));
        }
        // How long a place keeps a run that went home, where its step says nothing.
        String runsKept = ctx.getProperty("dbo.place.runs.keep");
        if (runsKept != null && !runsKept.isBlank()) {
            manager.finishedRunsKept(java.time.Duration.parse(runsKept));
        }
        // How long the durable substrate keeps a workflow the store finished.
        String finishedKept = ctx.getProperty("dbo.substrate.finished.keep");
        if (finishedKept != null && !finishedKept.isBlank()) {
            manager.finishedWorkflowsKept(java.time.Duration.parse(finishedKept));
        }
        String management = ctx.getProperty("dbo.tenant.management.spec");
        if (management != null && !management.isBlank()) {
            try {
                manager.manages(Path.of(management));
            } catch (RuntimeException e) {
                LOG.error("the management tenant did not come up, so this deployment serves "
                        + "nothing: spec={}", management, e);
                manager.close();
                manager = null;
                throw e;
            }
        }
        // Where the declarations are read from, when a host says. Before
        // start, like the substrate below: a source swapped under a running
        // scan would make one round read one deployment and the next another.
        String places = ctx.getProperty(PLACES);
        if (places != null && !places.isBlank()) {
            PlacesConfigSource sited = new PlacesConfigSource(Path.of(places),
                    declarations != null ? declarations
                            : new cloud.jengu.dbo.sync.DirectoryConfigSource(dir,
                                    TenantDeclarationModel.TYPE, ".json"));
            manager.declaredFrom(sited);
            sited.servedBy(manager);
            origins = new ServiceTracker<>(ctx, cloud.jengu.dbo.runner.transport.Origin.class,
                    new ServiceTrackerCustomizer<>() {
                        @Override
                        public cloud.jengu.dbo.runner.transport.Origin addingService(
                                ServiceReference<cloud.jengu.dbo.runner.transport.Origin> ref) {
                            cloud.jengu.dbo.runner.transport.Origin origin = ctx.getService(ref);
                            sited.reaches(origin);
                            return origin;
                        }

                        @Override
                        public void modifiedService(
                                ServiceReference<cloud.jengu.dbo.runner.transport.Origin> ref,
                                cloud.jengu.dbo.runner.transport.Origin origin) {
                        }

                        @Override
                        public void removedService(
                                ServiceReference<cloud.jengu.dbo.runner.transport.Origin> ref,
                                cloud.jengu.dbo.runner.transport.Origin origin) {
                            sited.letGo(origin);
                            ctx.ungetService(ref);
                        }
                    });
            origins.open();
            answerers = new ServiceTracker<>(ctx, cloud.jengu.dbo.runner.transport.Calls.Answerer.class,
                    new ServiceTrackerCustomizer<>() {
                        @Override
                        public cloud.jengu.dbo.runner.transport.Calls.Answerer addingService(
                                ServiceReference<cloud.jengu.dbo.runner.transport.Calls.Answerer> ref) {
                            cloud.jengu.dbo.runner.transport.Calls.Answerer answerer = ctx.getService(ref);
                            manager.answers(answerer);
                            return answerer;
                        }

                        @Override
                        public void modifiedService(
                                ServiceReference<cloud.jengu.dbo.runner.transport.Calls.Answerer> ref,
                                cloud.jengu.dbo.runner.transport.Calls.Answerer answerer) {
                        }

                        @Override
                        public void removedService(
                                ServiceReference<cloud.jengu.dbo.runner.transport.Calls.Answerer> ref,
                                cloud.jengu.dbo.runner.transport.Calls.Answerer answerer) {
                            manager.answersNoMore(answerer);
                            ctx.ungetService(ref);
                        }
                    });
            answerers.open();
        } else if (declarations != null) {
            manager.declaredFrom(declarations);
        }
        // A runtime can be asked what it is serving, when a deployment has
        // said who may ask.
        manager.serveRuntimeState(ctx.getProperty("dbo.tenant.ops.token"));
        // And erased, by whoever a deployment gave erasure to: a token of its
        // own, because it is the one act here that cannot be undone.
        manager.serveErasure(ctx.getProperty("dbo.tenant.erase.token"));
        // Contact, per node: named by the deployment where it says, and timed
        // on one thread of its own so a listener is told in order and never
        // on the thread of the request that was heard.
        String node = ctx.getProperty(NODE_NAME);
        contactTimers = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                runnable -> Thread.ofPlatform().name("dbo-contact").daemon(true)
                        .unstarted(runnable));
        manager.contacts(new cloud.jengu.dbo.work.Contacts(
                node == null || node.isBlank() ? TenantRuntimeManager.defaultNodeName() : node,
                java.time.Clock.systemUTC(), contactTimers,
                (listener, threw) -> LOG.warn("a contact listener threw: {}", listener, threw)));
        String limit = ctx.getProperty(ContactLane.HEARTBEAT_LIMIT);
        if (limit != null && !limit.isBlank()) {
            // A mistyped number keeps the default and says so, as every other
            // dial here does: refusing to serve over it would take tenants
            // down for a setting about what workers may say.
            try {
                manager.heartbeatLimit(Integer.parseInt(limit.trim()));
            } catch (IllegalArgumentException notABound) {
                LOG.warn("{}={} is not a number of bytes; keeping {}", ContactLane.HEARTBEAT_LIMIT,
                        limit, ContactLane.DEFAULT_HEARTBEAT_LIMIT);
            }
        }
        // Starting work on a tenant from beside the store: one service for
        // every tenant this node serves, which answers for a tenant it does
        // not as the door would.
        initiator = ctx.registerService(cloud.jengu.dbo.work.RunInitiator.class,
                manager.runInitiator(), null);
        watchExtensions(ctx);
        // The durable substrate, when this deployment has one: each tenant's
        // lane then has a door on the stream beside its HTTP door, for a
        // fleet that connects to the substrate and to nothing else.
        String substrateUrl = ctx.getProperty("dbo.substrate.url");
        if (substrateUrl != null) {
            com.zaxxer.hikari.HikariConfig substrate = new com.zaxxer.hikari.HikariConfig();
            // Connections the stream bundle's driver opens, because the doors
            // run the durable layer from that bundle. A pool given the URL is
            // handed whichever copy of the driver registered first — under the
            // Spring Boot assemblies, the application's — which no door's
            // listener can unwrap: each retries once a second and its
            // wake-ups degrade to polls.
            substrate.setDataSource(new cloud.jengu.dbo.stream.SubstrateConnections(
                    substrateUrl, ctx.getProperty("dbo.substrate.user"),
                    ctx.getProperty("dbo.substrate.password")));
            // Sized for no doors yet: the manager grows it as each tenant's
            // door opens and shrinks it as one closes, because what the pool
            // carries is per door and how many doors there will be is not
            // known here. Hikari's default of ten, whatever it carries, is
            // short of a sample world's eight doors.
            substrate.setMaximumPoolSize(TenantRuntimeManager.substratePoolFor(0));
            substrate.setMinimumIdle(1);
            substrate.setPoolName("dbo-substrate");
            manager.substrate(new com.zaxxer.hikari.HikariDataSource(substrate));
        }
        // How many tenants this node brings up at once. Small by default
        // because each bring-up holds a validator, and what limits a node is
        // how many of those it can hold rather than how many tenants it can
        // start — so raising it is a deployment saying it has the heap, which
        // is not something this store can find out for itself.
        int together = broughtUpTogether(ctx.getProperty(BRING_UP_TOGETHER),
                DEFAULT_BROUGHT_UP_TOGETHER);
        manager.broughtUpTogether(together);
        int streams = broughtUpTogether(ctx.getProperty(STREAMS_TOGETHER),
                DEFAULT_STREAMS_TOGETHER);
        manager.streamsTogether(streams);
        LOG.info("tenant bring-up: together={} streams={} poll={}ms", together, streams, 2_000);
        manager.start(2_000);
    }

    @Override
    public void stop(BundleContext ctx) {
        LOG.info("shutdown requested: component=dbo-server");
        if (tracker != null) {
            tracker.close();
        }
        if (servers != null) {
            servers.close();
        }
        if (sources != null) {
            sources.close();
        }
        if (answerers != null) {
            answerers.close();
        }
        if (origins != null) {
            origins.close();
        }
        // Before the manager, so nothing is selected for a tenant that is on
        // its way down.
        if (lifecycle != null) {
            lifecycle.close();
        }
        if (performers != null) {
            // Before the manager goes: closing the tracker withdraws each
            // bean, and a bean withdrawn afterwards would be withdrawn from a
            // consumer that has already shut down.
            performers.close();
            performers = null;
        }
        if (pages != null) {
            pages.close();
        }
        if (claims != null) {
            claims.close();
        }
        if (observers != null) {
            observers.close();
        }
        if (initiator != null) {
            initiator.unregister();
            initiator = null;
        }
        if (carriers != null) {
            carriers.close();
            carriers = null;
        }
        if (contactListeners != null) {
            contactListeners.close();
            contactListeners = null;
        }
        if (contactTimers != null) {
            contactTimers.shutdownNow();
            contactTimers = null;
        }
        if (manager != null) {
            manager.close();
            manager = null;
        }
        if (defaultProvisioner != null) {
            defaultProvisioner.unregister();
        }
        if (localProvisioner != null) {
            localProvisioner.close();
        }
    }
}
