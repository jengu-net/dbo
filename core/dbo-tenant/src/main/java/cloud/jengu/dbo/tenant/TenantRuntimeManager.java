package cloud.jengu.dbo.tenant;

import cloud.jengu.dbo.tenant.api.TenantDomain;
import cloud.jengu.dbo.tenant.api.TenantFacts;
import cloud.jengu.dbo.tenant.api.TenantLifecycleListener;
import cloud.jengu.dbo.tenant.api.TenantObserver;
import cloud.jengu.dbo.tenant.api.TenantPoint;
import cloud.jengu.dbo.core.api.ObjectStore;
import cloud.jengu.dbo.core.api.feed.ChangeFeed;
import cloud.jengu.dbo.fhir.common.FhirStoreFacade;
import cloud.jengu.dbo.fhir.common.FhirTerminology;
import cloud.jengu.dbo.fhir.common.FhirVersion;
import cloud.jengu.dbo.fhir.common.FhirVersions;
import cloud.jengu.dbo.postgres.PgChangeFeed;
import cloud.jengu.dbo.postgres.PgObjectStore;
import cloud.jengu.dbo.rest.FhirHttpServer;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * Turns tenant spec files into live tenant service sets:
 * spec appears → provision (via the mandatory {@link TenantDatabaseProvisioner})
 * → personality + engine + facade + feed → FHIR endpoint at
 * {@code /t/<code>/fhir} on ONE shared port (the interim until the routing
 * layer) → listener callback (the OSGi activator registers services there).
 *
 * <p>Spec removal RETRACTS (endpoint down, pool released — data untouched);
 * erasure is only ever the explicit provisioner {@code deprovision}.
 */
public final class TenantRuntimeManager implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger("dbo.tenant");

    /** The last reported tenant set, so the rollup reports change rather than time. */
    private volatile String lastRollup;

    /** Bring-up failures already reported, so a permanent one is said once. */
    private final Set<String> reportedFailures = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * What this runtime is doing about each tenant it has been told about
     * — kept as the scan goes rather than derived afterwards.
     *
     * <p>Derived afterwards, it would have to re-read the spec directory, and
     * the answer would agree with the configuration by construction: the
     * caller asking is comparing this against that directory, so an answer
     * taken from it is a report that can only ever say "no drift".
     */
    private final Map<String, TenantState.State> states = new ConcurrentHashMap<>();

    public record TenantRuntime(
            TenantSpec spec,
            ObjectStore engine,
            FhirStoreFacade store,
            /** This tenant's records: what happened here. */
            ChangeFeed feed,
            /**
             * What its face gave it: profiles, parameters, vocabularies.
             *
             * <p>A second feed rather than a filter on the first, because the
             * two move for different reasons and are read by different
             * readers. A subscriber to a face wants the definitions and would
             * otherwise page through every patient a root happens to hold to
             * find the next profile, and the cursor an image is cut at has to
             * be a definitions cursor while records keep moving past it.
             */
            ChangeFeed definitionsFeed,
            FhirHttpServer endpoint,
            /**
             * This tenant's own grain codec. A stream between two tenants needs
             * BOTH ends' — reassembly reads the source's native form and the
             * destination writes its own — so each runtime carries its own
             * rather than the wiring building one from whichever store is handy.
             */
            cloud.jengu.dbo.core.face.GrainCodec grain,

            /**
             * This tenant's replication lane — the one instance of it.
             *
             * <p>It is here because a lane is not a surface: the HTTP door at
             * {@code /t/{code}/replication} is one caller of it, and a bundle
             * in the same framework is another. Building the second caller its
             * own would give one peer two sets of cursors, so the runtime
             * carries the lane and everyone is handed the same object.
             *
             * <p>Never null. The lane's bookkeeping types are registered for
             * every tenant, so every tenant has one; what a tenant may not
             * have is the door, which needs an authority to say who is asking.
             */
            cloud.jengu.dbo.sync.Lanes replication,

            /**
             * Binary content this tenant holds, whole.
             *
             * <p>On the runtime rather than reached for, and pointed at this
             * tenant's own database, which is the entire reason erasure gets
             * to it: dropping the tenant drops what the tenant held. A blob
             * store built somewhere else would be a second place erasure has
             * to remember, and a place nobody remembers is a place that keeps
             * somebody's recording after they asked for it to be gone.
             */
            cloud.jengu.dbo.core.api.BlobStore blobs,

            /**
             * This tenant's own authority, or null where it has none.
             *
             * <p>Here for the reason the asking vocabulary is registered
             * beside the store: a thing reachable only by whoever can already
             * reach the engine is reachable by nobody. The authority is what
             * says who is asking, and a host that embedded this framework has
             * exactly one way to answer that question about a tenant's own
             * tokens — this object. Without it such a host either takes a
             * second issuer's word about somebody else's records, or it
             * reimplements the verification, and both are worse than handing
             * over the thing that already knows.
             *
             * <p><b>Null is a real answer.</b> A tenant declared without an
             * authority has none, and nothing of it is registered: a host
             * asking gets nothing, rather than something that admits
             * everybody.
             */
            cloud.jengu.dbo.auth.TenantAuthority authority) {}

    /**
     * This tenant's blob store, sealing where it can.
     *
     * <p>A tenant with no vault keeps content plainly and its door says so —
     * it refuses content named for a person rather than storing it in the
     * clear while whoever wrote it believes it is protected.
     */
    private cloud.jengu.dbo.core.api.BlobStore blobsFor(TenantSpec spec,
            cloud.jengu.dbo.core.api.BlobStore plain,
            cloud.jengu.dbo.rest.AuditProjection.Recorder trail) {
        cloud.jengu.dbo.pdi.PersonVault vault = vaults.get(spec.code());
        java.util.Set<String> windowed = new java.util.HashSet<>();
        spec.policies().content().forEach((kind, declared) -> {
            if (declared.sealedToWindow()) {
                windowed.add(kind);
            }
        });
        return new DeclaredContent(spec.code(), vault == null ? plain
                : new cloud.jengu.dbo.pdi.SealingBlobStore(plain, vault, windowed),
                spec.policies().content(), trail);
    }

    /**
     * A face root gets its face from an image, or reads the packages and
     * leaves one behind.
     *
     * <p>Decided inside the lock rather than around it, because the decision
     * is the expensive part. Several roots coming up together would otherwise
     * all look, all miss, and all read the same packages through — and then
     * cut the same image on top of each other, having already spent what the
     * image was for. Holding the lock across looking, loading and cutting
     * means the first pays and the rest wait seconds and load.
     */
    private void faceRootTakesItsFace(TenantSpec spec, cloud.jengu.dbo.core.api.ObjectStore engine,
            FhirStoreFacade store, TenantRuntime runtime, javax.sql.DataSource dataSource) {
        java.nio.file.Path directory = faceImages;
        if (directory == null) {
            FaceRoot.load(spec, engine, store, runtime.grain());
            return;
        }
        try (AutoCloseable held = FaceWarmup.whileNobodyElseIsCutting(directory, spec.face())) {
            String notFromAnImage = FaceBringUp.aRootFrom(directory, spec.face(), spec.face(),
                    dataSource);
            if (notFromAnImage == null) {
                store.shapesChanged();
                caughtUpOnItsOwnFace(runtime);
                return;
            }
            LOG.info("face root {} is reading its packages: {}", spec.code(), notFromAnImage);
            FaceRoot.load(spec, engine, store, runtime.grain());
            // Published to the runtimes map only later, and cutting reads it
            // from there — so the root is registered for the length of the cut
            // and taken out again if anything about this bring-up fails.
            runtimes.put(spec.code(), runtime);
            try {
                FaceWarmup.Outcome cut = FaceWarmup.cutHoldingTheLock(this, spec.code(), directory);
                if (cut instanceof FaceWarmup.Outcome.NotYet notYet) {
                    LOG.info("face {} was not cut: {}", spec.face(), notYet.why());
                }
            } finally {
                runtimes.remove(spec.code());
            }
        } catch (java.io.IOException | RuntimeException couldNotCut) {
            LOG.warn("face {} could not be cut, so roots on it read their packages: {}",
                    spec.face(), withItsCauses(couldNotCut));
        } catch (Exception unexpected) {
            throw new IllegalStateException("the face could not be taken", unexpected);
        }
    }

    /** What the watch on a tenant's own definitions is called. */
    private static String shapesConsumer(String code) {
        return "shapes." + code;
    }

    /**
     * Puts the tenant's own watch at the head of its own face.
     *
     * <p>An image carries what the face published as well as what it holds, so
     * a tenant that loaded one has a feed full of definitions it already has
     * and has just built its view from. The watch exists to catch a profile
     * arriving by a path the facade cannot see; left at the beginning it would
     * instead find a whole face, rebuild a view that is already current and
     * reindex every type for no change at all.
     */
    private void caughtUpOnItsOwnFace(TenantRuntime runtime) {
        if (runtime.definitionsFeed() instanceof PgChangeFeed own) {
            own.resetConsumer(shapesConsumer(runtime.spec().code()), own.headCursor());
        }
    }

    /**
     * Cuts this face, if there is no image of it worth using.
     *
     * <p>On the first tenant that asks for it rather than on every root that
     * comes up. A deployment serving one face has no use for images of the
     * others, and a worker node may never want one at all — so the cost is
     * paid where the benefit is, by the tenant that is about to save fifty
     * seconds by not reading the same face through a chain.
     *
     * <p>Also when the image there is from another release. That case is the
     * one worth catching: it costs nothing visible, because the tenant comes
     * up correctly through the chain, and every tenant after it pays the same
     * again forever while a perfectly good image sits unused.
     *
     * <p>Never fatal. A face that could not be cut costs the tenants on it the
     * half minute they would have cost anyway.
     */
    private void cutTheFaceFor(TenantSpec spec, String rootCode, FaceBringUp.Outcome missing) {
        java.nio.file.Path directory = faceImages;
        if (directory == null || !missing.worthCutting()) {
            return;
        }
        LOG.info("cutting face {} because {}", spec.face(), missing.said());
        try {
            FaceWarmup.Outcome outcome = FaceWarmup.cut(this, rootCode, directory);
            if (outcome instanceof FaceWarmup.Outcome.NotYet notYet) {
                LOG.info("face {} was not cut: {}", spec.face(), notYet.why());
            }
        } catch (java.io.IOException | RuntimeException couldNotCut) {
            LOG.warn("face {} could not be cut, so tenants on it read it through the chain: {}",
                    spec.face(), withItsCauses(couldNotCut));
        }
    }

    /**
     * A dependent reached before its upstream. Not a failure: the scan comes
     * round again, and by then the upstream is up. It exists so the log can
     * say that rather than reporting an error that fixes itself.
     */
    static final class UpstreamNotReady extends IllegalStateException {
        UpstreamNotReady(String dependent, String upstream) {
            super("tenant '" + dependent + "' declares a dependency on '" + upstream
                    + "', which is not up yet — waiting for the next scan");
        }
    }

    public interface Listener {
        void tenantUp(TenantRuntime runtime);

        void tenantDown(String code);
    }

    private final Path directory;
    private final TenantDatabaseProvisioner provisioner;
    private final Listener listener;
    private final HttpServer sharedServer;

    /**
     * Whether this runtime is the one that has to take the server down.
     *
     * <p>A host that handed one in owns its lifetime — it bound it, it
     * started it, and it is serving things of its own on it. Stopping it here
     * would take an application's whole web tier down because a tenant
     * runtime was closed.
     */
    private final boolean ownsServer;

    /**
     * The port this deployment answers on, as declared.
     *
     * <p>Kept because a supplied server may never bind: one backed by
     * somebody else's web tier has no address of its own to report, and the
     * port the outside world reaches is a fact only the host has. A server
     * this runtime bound answers for itself, which is what makes port 0
     * — bind anywhere, then say where — keep working.
     */
    private final int declaredPort;
    private final String host;
    private final Map<String, TenantRuntime> runtimes = new ConcurrentHashMap<>();
    /**
     * Runtimes that are mounted and not yet wired. They are nobody's upstream
     * and answer no lookup; the map exists so that a bring-up which fails
     * half-way has one teardown path rather than an inline list of removals
     * that drifts from the real one.
     */
    private final Map<String, TenantRuntime> mounting = new ConcurrentHashMap<>();
    private final AuthorityConfig authorityConfig;

    /**
     * The versions this container can serve. A tenant's declared version is
     * resolved here (R6) — the wiring no longer knows which ones exist, so a
     * new one is a bundle rather than another branch.
     */
    private final FhirVersions versions;

    /**
     * The steps this container knows about, for classifying a mandatory
     * step's absence as an incident. Like {@link #versions}:
     * registry-backed in the container, classpath-backed on a plain JVM.
     */
    private final cloud.jengu.dbo.core.process.Steps steps;

    /** The classification itself, re-evaluated every scan. */
    private final StepIncidents stepIncidents = new StepIncidents();
    private final Map<String, String> authorityContexts = new ConcurrentHashMap<>();
    private final Map<String, String> identityContexts = new ConcurrentHashMap<>();
    private final Map<String, String> fleetContexts = new ConcurrentHashMap<>();
    /** Where each tenant reads its register, for the same teardown. */
    private final Map<String, String> registerContexts = new ConcurrentHashMap<>();
    private final Map<String, String> erasureContexts = new ConcurrentHashMap<>();
    private final Map<String, String> blobContexts = new ConcurrentHashMap<>();
    /**
     * Who to tell, per tenant, when one of its runs becomes claimable.
     *
     * <p>Held here as well as handed to the tenant's runs, so an in-JVM host
     * embedding this store can subscribe to the same seam its own lanes are
     * driven by — the embedded shape, where the store and the runner share a
     * process and there is no substrate between them.
     */
    private final Map<String, cloud.jengu.dbo.runner.InProcessWakeups> wakeups =
            new ConcurrentHashMap<>();
    private final Map<String, String> scimContexts = new ConcurrentHashMap<>();
    private final Map<String, cloud.jengu.dbo.pdi.PersonVault> vaults = new ConcurrentHashMap<>();
    private volatile cloud.jengu.dbo.auth.IdentityHub identityHub;
    private final Map<String, javax.sql.DataSource> tenantDataSources = new ConcurrentHashMap<>();
    /** Each tenant's trail handed to the archive it declares, before it leaves the store. */
    private final Map<String, java.util.List<cloud.jengu.dbo.policy.HandOff>> auditHandOffs =
            new ConcurrentHashMap<>();

    /**
     * Where the operator keeps the images faces were cut into, or null when it
     * keeps none and every tenant reads its face through the chain.
     *
     * <p>Set before serving begins and not after: a tenant already up has
     * taken its face by one route or the other, and changing the answer
     * underneath it would only affect the next one.
     */
    private volatile java.nio.file.Path faceImages = whereTheDeploymentSaid();

    /**
     * The image mount as the deployment names it, or null when it names none.
     *
     * <p>A path is a deployment fact like the database's host, so it arrives
     * the way those do rather than through a constructor every caller has to
     * learn about. A deployment that says nothing gets the behaviour it had
     * before there were images, which is the right default: images are an
     * optimisation with an operator's disk behind them, and taking one without
     * being asked is not this store's to decide.
     */
    private static java.nio.file.Path whereTheDeploymentSaid() {
        String named = System.getProperty("dbo.face.images");
        return named == null || named.isBlank() ? null : java.nio.file.Path.of(named);
    }
    private final Map<String, cloud.jengu.dbo.auth.IdentityHub> zoneHubs = new ConcurrentHashMap<>();
    /**
     * The tenants served here as a second place of the tenant of the same code
     * elsewhere. Named by the code alone: the origin is that tenant, and its
     * copies here say they came from it.
     */
    private final java.util.Set<String> places = ConcurrentHashMap.newKeySet();
    /** How each place reads its origin right now; absent while it cannot. */
    private final Map<String, OriginFeeds> originFeeds = new ConcurrentHashMap<>();
    /** When each stream last read its upstream to the end, by the stream's name. */
    private final Map<String, java.time.Instant> readToTheEnd = new ConcurrentHashMap<>();
    /**
     * The version of each tenant's authorisation its places were last handed,
     * by tenant and consumer.
     */
    private final Map<String, Map<String, Long>> authorisationHanded = new ConcurrentHashMap<>();
    /** What stands of each tenant's register, as its listeners are told it. */
    private final Map<String, StandingWatch> standings = new ConcurrentHashMap<>();
    /** Each place's own trail, handed to its tenant over the link it reads through. */
    private final Map<String, TrailPusher> trailPushers = new ConcurrentHashMap<>();
    /** Each place's work, handed up the link it reads through, as its trail is. */
    private final Map<String, RunsPusher> runsPushers = new ConcurrentHashMap<>();
    /** Events of the work feed read per answer to a place asking for its work. */
    private static final int PERFORMED_AT_ONCE = 200;
    /** What of each place's work stays at it and why, as last said: said again when it changes. */
    private final Map<String, String> keptAtPlaces = new ConcurrentHashMap<>();
    /**
     * Each tenant's declaration as it was last read, by code: what a place of
     * it elsewhere is handed, so the two are declared with the same text.
     */
    private final Map<String, String> declaredAs = new ConcurrentHashMap<>();
    /** The streams whose upstream could not be reached on their last round, said once. */
    private final java.util.Set<String> unreached = ConcurrentHashMap.newKeySet();
    private final Map<String, cloud.jengu.dbo.policy.RetentionSweep> sweeps = new ConcurrentHashMap<>();
    /**
     * The tenants' authorities, kept so the sweep can reach them: a retired
     * signing key has to be REMOVED eventually, or it goes on verifying and
     * the rotation was only cosmetic.
     */
    /**
     * The credential each zone's hub holds at that zone's authority.
     *
     * <p>Kept so the record the authority ensures and the secret the hub
     * presents stay the same string across a rebuild of the hub. It is minted
     * here because both sides of this ceremony are this deployment: where a
     * zone federates somewhere else, the secret is custody's and arrives
     * through broker secrets like any other.
     */
    private final Map<String, String> zoneHubSecrets =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final Map<String, cloud.jengu.dbo.auth.TenantAuthority> authorities =
            new ConcurrentHashMap<>();
    private final Map<String, String> maintenanceContexts = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * How long a participant may be behind and unmoving before its
     * declaration stops being a candidate. Long enough that a slow
     * participant is not disqualified for being slow, and short enough that
     * an operator asking "who is running this step" is not told about a
     * machine that left last week.
     */
    private static final java.time.Duration DECLARATION_PATIENCE =
            java.time.Duration.ofMinutes(2);
    /** Where each tenant's lane surface is mounted, for the same teardown. */
    private final Map<String, String> workContexts = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * Where a tenant's declared steps are started, and where a run of one
     * answers. Two paths because they are two acts, tracked together because
     * a retracted tenant takes both with it.
     */
    private final Map<String, java.util.List<String>> stepContexts =
            new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * Each tenant's door on the stream, while it is served and somebody can
     * ask through it; none unless a substrate was given.
     */
    private final Map<String, OpenDoor> doors = new java.util.concurrent.ConcurrentHashMap<>();

    /** A door, and its subscription to the tenant's wake-ups, which go together. */
    private record OpenDoor(cloud.jengu.dbo.stream.StreamDoor door, AutoCloseable heard)
            implements AutoCloseable {
        @Override
        public void close() {
            try {
                heard.close();
            } catch (Exception ignored) {
                // A subscription is a list entry; closing one cannot fail
                // in a way that should keep the door open.
            }
            door.close();
        }
    }

    /** When each serving tenant was last asked whether it wants a door, by code. */
    private final Map<String, Long> doorLooked = new java.util.concurrent.ConcurrentHashMap<>();

    /** How often a serving tenant without a door is asked again. */
    private static final long DOOR_LOOK_MILLIS = 30_000;
    private volatile javax.sql.DataSource substrate;
    /** The doors open or opening on it, which is what its pool is sized by. */
    private final java.util.concurrent.atomic.AtomicInteger doorsHeld =
            new java.util.concurrent.atomic.AtomicInteger();
    /**
     * The application-level processor this deployment enrols on every tenant
     * that admits a step it opens.
     *
     * <p>PUBLIC HALVES ONLY, which is the whole of why this can be the
     * deployment's to hand over: what a tenant records is what it will seal
     * to, and a copy of that record opens nothing. The private halves are the
     * processor's own and never reach here, exactly as a worker's are its own
     * (participants.md, in the crosscutting concepts).
     */
    private volatile Processor processor;

    /**
     * Who performs the deployment's steps, and what a tenant seals to it.
     *
     * @param name    the participant name the processor is enrolled under —
     *                the same name a run will record as having performed the
     *                work, because a tenant reading its trail should find one
     *                name and not two
     * @param sealing the public half a payload is wrapped to
     * @param signing the public half an opening it reports is checked against
     */
    public record Processor(String name,
            cloud.jengu.dbo.core.api.seal.ParticipantKey sealing,
            cloud.jengu.dbo.core.api.seal.SigningKey signing) {
    }

    /**
     * The processor this deployment performs fleet steps with.
     *
     * <p>Optional, like the substrate: a deployment that declares no steps
     * needs none, and one that declares steps and names no processor has
     * declared work nothing will perform — which the register still shows, so
     * a tenant is not misled about what is happening to its data.
     */
    public void processor(Processor performing) {
        this.processor = performing;
    }

    /**
     * The durable substrate this container opens each tenant's stream door
     * on. Optional: a container without one serves its lanes over HTTP and
     * in-process only, which is every container there was before the fleet.
     */
    public void substrate(javax.sql.DataSource substrate) {
        this.substrate = substrate;
    }

    /**
     * This node's contact with the workers of the steps somebody listens to.
     *
     * <p>One per node, over every tenant it serves, because contact is what a
     * node heard and a listener is told which node heard it. Until a host
     * names the node, it is named for the process it runs in.
     */
    private volatile cloud.jengu.dbo.work.Contacts contacts =
            new cloud.jengu.dbo.work.Contacts(defaultNodeName(), java.time.Clock.systemUTC(),
                    null, (listener, threw) -> LOG.warn("a contact listener threw: {}",
                            listener, threw));

    /**
     * Each tenant's verbs, for any transport: the dispatch every door this
     * tenant is reached by hands its asks to, by code.
     */
    private final Map<String, cloud.jengu.dbo.runner.transport.LaneVerbService> verbServices =
            new ConcurrentHashMap<>();

    /**
     * A tenant's verbs, for a host carrying them over a transport of its own:
     * it hands over what the caller presented and the verb, and the tenant
     * authenticates, authorises and dispatches as it does for its own doors.
     * Empty for a tenant with no authority, which has no way to say who is
     * asking.
     */
    public java.util.Optional<cloud.jengu.dbo.runner.transport.LaneVerbService> verbs(
            String code) {
        return java.util.Optional.ofNullable(verbServices.get(code));
    }

    private final Map<String, cloud.jengu.dbo.runner.transport.PlaceCalls> placeCalls =
            new ConcurrentHashMap<>();

    /**
     * The calls a tenant makes to its places (decision 014): asked here, answered by the place over the request it
     * holds open, or said at once not to be connected. Empty for a tenant this node does not serve.
     */
    public java.util.Optional<cloud.jengu.dbo.runner.transport.PlaceCalls> calls(String code) {
        return java.util.Optional.ofNullable(placeCalls.get(code));
    }

    private final java.util.Set<cloud.jengu.dbo.runner.transport.Calls.Answerer> answerers =
            ConcurrentHashMap.newKeySet();
    private final Map<String, cloud.jengu.dbo.runner.transport.Calls> callsFrom = new ConcurrentHashMap<>();
    private final Map<String, cloud.jengu.dbo.runner.transport.CallLine> callLines = new ConcurrentHashMap<>();
    /** How often each person asks each kind at a place: kept across its line re-opening, in memory. */
    private final Map<String, CallRate> callRates = new ConcurrentHashMap<>();

    /** What this node answers calls of a kind with, at every place it serves. */
    public void answers(cloud.jengu.dbo.runner.transport.Calls.Answerer answerer) {
        answerers.add(answerer);
        callsFrom.keySet().forEach(this::holdTheLine);
    }

    /** An answerer gone: its kind is no longer answered here. */
    public void answersNoMore(cloud.jengu.dbo.runner.transport.Calls.Answerer answerer) {
        answerers.remove(answerer);
        callsFrom.keySet().forEach(this::holdTheLine);
    }

    /**
     * The line a place holds for its origin's calls, or null when the link carries none or is let go. The place holds
     * it open while something here answers a kind.
     */
    public void callsThrough(String place, cloud.jengu.dbo.runner.transport.Calls calls) {
        if (calls == null) {
            callsFrom.remove(place);
        } else {
            callsFrom.put(place, calls);
        }
        holdTheLine(place);
    }

    private synchronized void holdTheLine(String place) {
        cloud.jengu.dbo.runner.transport.CallLine held = callLines.remove(place);
        if (held != null) {
            held.close();
        }
        cloud.jengu.dbo.runner.transport.Calls calls = callsFrom.get(place);
        if (calls != null && !answerers.isEmpty()) {
            // Each asker checked against the origin's keys, for calls only: never
            // registered with this place's own authority, which signs nobody in
            // on the origin's word.
            cloud.jengu.dbo.auth.OriginCallers callers = new cloud.jengu.dbo.auth.OriginCallers(() -> {
                cloud.jengu.dbo.runner.transport.Calls.Vouching vouching = calls.vouching();
                return new cloud.jengu.dbo.auth.OriginCallers.Keys(vouching.issuer(), vouching.jwks());
            });
            // And every call passes the membrane before anything answers it: a
            // step declared answered live here, the asker's to take, its
            // purpose agreed in the register as this place holds it, asked
            // through its slots and answered with its declared fields only.
            CallMembrane membrane = new CallMembrane(
                    () -> runtime(place).map(TenantRuntime::spec).orElse(null),
                    () -> registerStanding(place).now(),
                    callRates.computeIfAbsent(place, code -> new CallRate()));
            callLines.put(place, cloud.jengu.dbo.runner.transport.CallLine.open(place, calls,
                    token -> callers.verified(token).map(caller ->
                            new cloud.jengu.dbo.runner.transport.Calls.Asker(caller.subject(),
                                    caller.person(), caller.scopes(), caller.roles())),
                    membrane.around(java.util.List.copyOf(answerers)),
                    // Each call on the place's own trail, answered or refused,
                    // as the person who asked: home with the rest of it.
                    new CallTrail(() -> runtime(place).map(TenantRuntime::engine)
                            .filter(cloud.jengu.dbo.policy.PolicyObjectStore.class::isInstance)
                            .map(cloud.jengu.dbo.policy.PolicyObjectStore.class::cast)
                            .orElse(null))));
        }
    }

    /**
     * Carriers a host registered for the stream protocol, and the door each
     * holds open per tenant.
     */
    private final Map<cloud.jengu.dbo.runner.transport.StreamCarrier, Map<String, OpenDoor>>
            carried = new ConcurrentHashMap<>();

    /**
     * Carries every tenant's stream over this carrier too, from now on: a
     * door opens on it for each tenant this node serves verbs for, and for
     * each that comes up later.
     */
    public void carrying(cloud.jengu.dbo.runner.transport.StreamCarrier carrier) {
        carried.putIfAbsent(carrier, new ConcurrentHashMap<>());
        verbServices.keySet().forEach(code -> openOn(carrier, code));
    }

    /** Stops carrying over this carrier, closing the doors it held. */
    public void notCarrying(cloud.jengu.dbo.runner.transport.StreamCarrier carrier) {
        Map<String, OpenDoor> open = carried.remove(carrier);
        if (open != null) {
            open.values().forEach(OpenDoor::close);
        }
    }

    /**
     * A tenant's door on a host's carrier. One that will not open is said
     * once and leaves the tenant serving everything else, as a door on the
     * substrate does.
     */
    private void openOn(cloud.jengu.dbo.runner.transport.StreamCarrier carrier, String code) {
        Map<String, OpenDoor> open = carried.get(carrier);
        cloud.jengu.dbo.runner.transport.LaneVerbService verbs = verbServices.get(code);
        cloud.jengu.dbo.runner.InProcessWakeups claimable = wakeups.get(code);
        if (open == null || verbs == null || claimable == null) {
            return;
        }
        try {
            open.computeIfAbsent(code, opening -> {
                cloud.jengu.dbo.stream.StreamDoor door =
                        new cloud.jengu.dbo.stream.StreamDoor(carrier, code, verbs);
                return new OpenDoor(door, claimable.wake(door::workAppeared));
            });
        } catch (RuntimeException notOpened) {
            if (reportedFailures.add(code + ":carried door:" + notOpened)) {
                LOG.warn("tenant {}: its door on a host's carrier did not open", code, notOpened);
            }
        }
    }

    /**
     * The steps a tenant starts by itself: its own, and those the deployment
     * performs for every tenant that start themselves or last, where this
     * tenant admits them — a required one it cannot decline — held as it
     * holds its own, so the same clock and watches run them.
     */
    List<TenantSpec.Step> selfStartingSteps(TenantSpec spec) {
        List<TenantSpec.Step> steps = new java.util.ArrayList<>(spec.steps());
        java.util.Set<String> declined = new java.util.HashSet<>(spec.declines());
        for (TenantSpec.FleetStep fleet : declaredFleetSteps) {
            if ((fleet.starts() != null || fleet.lasts())
                    && (fleet.required() || !declined.contains(fleet.code()))) {
                steps.add(fleet.asStep());
            }
        }
        return steps;
    }

    /**
     * Every serving tenant's self-starting steps brought into line with what
     * the deployment now performs for them, where they stand: a step declared
     * after they came up reaches them without a rebuild.
     */
    private void fleetStartsChanged() {
        selfStarting.forEach((code, starting) -> {
            TenantRuntime serving = runtimes.get(code);
            if (serving == null) {
                return;
            }
            List<TenantSpec.Step> steps = selfStartingSteps(serving.spec());
            try {
                starting.redeclared(steps);
                StepWatches watching = watches.get(code);
                if (watching != null) {
                    watching.redeclared(steps);
                }
            } catch (RuntimeException failed) {
                LOG.warn("tenant {}: what the deployment starts in it could not be brought "
                        + "into line", code, failed);
            }
        });
    }

    /** Each tenant's way of starting work in this process, by code. */
    private final Map<String, StepSurface> starters = new ConcurrentHashMap<>();

    /** What each tenant's steps that start on a change watch its feed for, by code. */
    private final Map<String, StepWatches> watches = new ConcurrentHashMap<>();

    /** Each tenant's steps that start themselves, by code, where it has any. */
    private final Map<String, SelfStarting> selfStarting = new ConcurrentHashMap<>();

    /** What tells a tenant a tick is due: the store's own unless a host brought one. */
    private volatile cloud.jengu.dbo.work.StepScheduler stepScheduler =
            new cloud.jengu.dbo.stream.DbosStepScheduler();

    /**
     * The scheduler a hosting framework brings, in place of the store's own,
     * for every tenant brought up after this. It is trusted with the timing
     * alone: what a tick starts, whether a step is paused and what a missed
     * tick becomes stay the store's.
     */
    public TenantRuntimeManager stepScheduler(cloud.jengu.dbo.work.StepScheduler scheduler) {
        this.stepScheduler = java.util.Objects.requireNonNull(scheduler, "scheduler");
        return this;
    }

    /** One tenant's self-starting steps, where it has any here. */
    java.util.Optional<SelfStarting> selfStarting(String code) {
        return java.util.Optional.ofNullable(selfStarting.get(code));
    }

    /**
     * Starting a run on a tenant this node serves, from inside its process,
     * and hearing back how it ended — the step door's acts without the door.
     *
     * <p>What a bundle beside the store starts work with; an application
     * reaching a tenant over HTTP holds the same contract bound to the door.
     * A tenant this node does not serve, or one that declares no steps,
     * answers 404 as the door would.
     */
    public cloud.jengu.dbo.work.RunInitiator runInitiator() {
        return runInitiator(null, null, null);
    }

    /**
     * The same, for the person named, or for the application itself where
     * nobody is: what it starts names that person as having asked, and what
     * it says of lasting work is theirs on the trail. Where the person acts
     * in a role, a step that role does not perform is refused.
     */
    private cloud.jengu.dbo.work.RunInitiator runInitiator(String person, String role, String owner) {
        return new cloud.jengu.dbo.work.RunInitiator() {
            @Override
            public cloud.jengu.dbo.work.RunInitiator ownedBy(String holder) {
                if (holder != null && !cloud.jengu.dbo.work.Run.namesAHolder(holder)) {
                    throw new IllegalArgumentException("who holds work is named by reference, "
                            + "such as Device/<id> or Device?identifier=<system>|<value>, and '"
                            + holder + "' is neither");
                }
                return runInitiator(person, role, holder);
            }

            @Override
            public cloud.jengu.dbo.work.RunInitiator actingFor(String someone) {
                return actingFor(someone, null);
            }

            @Override
            public cloud.jengu.dbo.work.RunInitiator actingFor(String someone, String inRole) {
                if (someone == null) {
                    return runInitiator(null, null, owner);
                }
                if (someone.indexOf('/') <= 0) {
                    // A bare name is how a client is recorded, so a person
                    // named by one would read on the Task as an application.
                    throw new IllegalArgumentException("a person is named by reference, "
                            + "such as Practitioner/<id>, and '" + someone + "' is not one");
                }
                if (inRole != null && !someone.startsWith("Practitioner/")) {
                    throw new IllegalArgumentException("a role is held by a practitioner, "
                            + "and '" + someone + "' is not one");
                }
                return runInitiator(someone, inRole, owner);
            }

            /** Why the person may not do the step in their role, or null where they may. */
            private String refused(String tenant, String step) {
                if (role == null) {
                    return null;
                }
                cloud.jengu.dbo.auth.TenantAuthority authority = authority(tenant);
                if (authority == null) {
                    return "the tenant '" + tenant + "' has no authority to say what '" + role + "' performs";
                }
                return authority.refusesStep(person.substring("Practitioner/".length()), role, step)
                        .orElse(null);
            }

            @Override
            public Started starting(String tenant, String step,
                    Map<String, Slot> inputs, String key) {
                return starting(tenant, step, inputs, key, null);
            }

            @Override
            public Started starting(String tenant, String step,
                    Map<String, Slot> inputs, String key,
                    cloud.jengu.dbo.work.Run.Addressee addressee) {
                return starting(tenant, step, inputs, key, addressee, null);
            }

            @Override
            public Started starting(String tenant, String step,
                    Map<String, Slot> inputs, String key,
                    cloud.jengu.dbo.work.Run.Addressee addressee, String partOf) {
                return starting(tenant, step, inputs, key, addressee, partOf, null);
            }

            @Override
            public Started starting(String tenant, String step,
                    Map<String, Slot> inputs, String key,
                    cloud.jengu.dbo.work.Run.Addressee addressee, String partOf,
                    String crossingTo) {
                StepSurface starter = starters.get(tenant);
                if (starter == null) {
                    return new Started(404, null, null, "{\"error\":\"not_found\","
                            + "\"detail\":\"this node starts no work on '" + tenant + "'\"}");
                }
                String refusal = refused(tenant, step);
                if (refusal != null) {
                    return new Started(403, null, null, "{\"error\":\"forbidden\",\"detail\":"
                            + cloud.jengu.dbo.work.RunInitiator.quoted(refusal) + "}");
                }
                StringBuilder named = new StringBuilder();
                inputs.forEach((slot, filled) -> named.append(named.length() == 0 ? "" : ",")
                        .append(cloud.jengu.dbo.work.RunInitiator.quoted(slot)).append(':').append(filled.rendered()));
                Object body = Json.parse("{\"inputs\":{" + named + "}"
                        + (key == null ? "" : ",\"scope\":"
                        + cloud.jengu.dbo.work.RunInitiator.quoted(key))
                        + cloud.jengu.dbo.work.RunInitiator.addressed(addressee)
                        + cloud.jengu.dbo.work.RunInitiator.partOf(partOf)
                        + cloud.jengu.dbo.work.RunInitiator.crossing(crossingTo)
                        + cloud.jengu.dbo.work.RunInitiator.owner(owner) + "}");
                StepSurface.Started started = starter.starting(step, body, person);
                return new Started(started.status(),
                        cloud.jengu.dbo.work.RunInitiator.field(started.body(), "run"),
                        cloud.jengu.dbo.work.RunInitiator.field(started.body(), "key"),
                        started.body());
            }

            @Override
            public Started saying(String tenant, String run, String act,
                    Map<String, String> said) {
                StepSurface starter = starters.get(tenant);
                if (starter == null) {
                    return new Started(404, null, null, "{\"error\":\"not_found\"}");
                }
                String refusal = starter.stepOf(run).map(step -> refused(tenant, step)).orElse(null);
                if (refusal != null) {
                    return new Started(403, null, null, "{\"error\":\"forbidden\",\"detail\":"
                            + cloud.jengu.dbo.work.RunInitiator.quoted(refusal) + "}");
                }
                StringBuilder body = new StringBuilder();
                said.forEach((name, value) -> body.append(body.isEmpty() ? "" : ",")
                        .append(cloud.jengu.dbo.work.RunInitiator.quoted(name)).append(':')
                        .append(cloud.jengu.dbo.work.RunInitiator.quoted(value)));
                StepSurface.Started answered = starter.saying(run, act,
                        Json.parse("{" + body + "}"), person == null ? "in-process" : person);
                return new Started(answered.status(),
                        cloud.jengu.dbo.work.RunInitiator.field(answered.body(), "run"),
                        cloud.jengu.dbo.work.RunInitiator.field(answered.body(), "key"),
                        answered.body());
            }

            @Override
            public Answer answer(String tenant, String run) {
                StepSurface starter = starters.get(tenant);
                if (starter == null) {
                    return new Answer(404, "{\"error\":\"not_found\"}");
                }
                StepSurface.Started answered = starter.answering(run);
                return new Answer(answered.status(), answered.body());
            }
        };
    }

    /** What every lane built here tells when a worker is heard. */
    public void contacts(cloud.jengu.dbo.work.Contacts heard) {
        this.contacts = heard;
    }

    public cloud.jengu.dbo.work.Contacts contacts() {
        return contacts;
    }

    private volatile int heartbeatLimit = ContactLane.DEFAULT_HEARTBEAT_LIMIT;

    /** How large a heartbeat's statistics may be on this node, in bytes. */
    public void heartbeatLimit(int bytes) {
        if (bytes < 1) {
            throw new IllegalArgumentException("a heartbeat limit is a number of bytes, and "
                    + bytes + " is not one");
        }
        this.heartbeatLimit = bytes;
    }

    /** The host and process, which is a name until a deployment gives the node one. */
    static String defaultNodeName() {
        String host;
        try {
            host = java.net.InetAddress.getLocalHost().getHostName();
        } catch (java.io.IOException unnamed) {
            host = "localhost";
        }
        return host + "/" + ProcessHandle.current().pid();
    }

    /**
     * What a pool onto the substrate has to hold for this many doors.
     *
     * <p>Each door needs {@link cloud.jengu.dbo.stream.SubstrateCarrier#CONNECTIONS},
     * one of them for as long as it is open; the two beyond them are what is
     * not any one door's — a door being opened, which migrates and counts its
     * generations before it is a door, and a payload set aside beside a
     * message.
     */
    static int substratePoolFor(int doorsOpen) {
        return doorsOpen * cloud.jengu.dbo.stream.SubstrateCarrier.CONNECTIONS + 2;
    }

    /**
     * The substrate's pool, resized to the doors it carries or is about to.
     *
     * <p>Only when the pool is one that can say so: a deployment that handed
     * in a data source of its own sized it itself, and is told nothing.
     */
    private void sizeSubstrate() {
        if (substrate instanceof com.zaxxer.hikari.HikariDataSource pool) {
            // Read under the lock rather than passed in, so two doors opening
            // at once cannot leave the smaller of their two answers in place.
            synchronized (doorsHeld) {
                pool.getHikariConfigMXBean().setMaximumPoolSize(
                        substratePoolFor(doorsHeld.get()));
            }
        }
    }

    /**
     * Whether a tenant has anybody who could ask through a door on the stream.
     *
     * <p>A door on the stream admits an ask by the asker's signature and by
     * nothing else — that plane carries no token — so it serves only a
     * participant enrolled with a key it signs with. Until one is, the door
     * would refuse every ask, and it costs a durable-workflow instance and
     * three substrate connections to do so: a world of twenty tenants paid
     * twenty of them for the one or two anybody reached that way.
     *
     * <p>Not the deployment's own processor. It is enrolled with keys on
     * every tenant whose register holds a step, so that a payload can be
     * sealed to it and its openings checked — but it asks through the lane
     * in this process, never through a door, and a door opened for it would
     * be every tenant's again.
     *
     * <p>Not a declared lane either. Where a host's lane is declared is a fact
     * about the host's configuration, which this container sees only when
     * the host is inside it; an enrolment is on the tenant wherever the host
     * runs.
     */
    private boolean wantsADoor(cloud.jengu.dbo.auth.TenantAuthority authority) {
        Processor performing = processor;
        return authority.signers().stream()
                .anyMatch(signer -> performing == null || !signer.equals(performing.name()));
    }

    /**
     * Opens a tenant's door on the stream if a substrate was given, none is
     * open, and somebody could ask through one.
     *
     * <p>At most once per tenant, however many enrolments or passes ask at
     * the same moment: the map's own entry is the lock, so a tenant taken
     * down meanwhile either finds the door and closes it or is found gone and
     * gets none.
     */
    private void openTheDoorIfWanted(String code, cloud.jengu.dbo.auth.TenantAuthority authority,
            cloud.jengu.dbo.runner.transport.LaneVerbService verbs,
            cloud.jengu.dbo.runner.InProcessWakeups claimable) {
        if (substrate == null || doors.containsKey(code) || !wantsADoor(authority)) {
            return;
        }
        doors.computeIfAbsent(code, opening -> {
            // Taken down, or brought up again as somebody else, while this
            // was deciding: a door opened now would serve nobody's tenant.
            cloud.jengu.dbo.auth.TenantAuthority now = authorities.get(code);
            if (now != null && now != authority) {
                return null;
            }
            // Grown BEFORE the door opens, because opening one is when its
            // listener takes the connection it then keeps. Counted rather
            // than read off the map, since several tenants open at once and
            // a door being opened is not in it yet.
            doorsHeld.incrementAndGet();
            sizeSubstrate();
            cloud.jengu.dbo.stream.StreamDoor door;
            try {
                door = new cloud.jengu.dbo.stream.StreamDoor(substrate, code, verbs);
            } catch (RuntimeException notOpened) {
                doorsHeld.decrementAndGet();
                sizeSubstrate();
                throw notOpened;
            }
            LOG.info("stream door opened: tenant={}", code);
            // The door is how a tenant says it has work to a participant that
            // holds no connection into it: a run becoming claimable reaches
            // the door, which publishes it on the substrate the participant is
            // already listening to. Subscribed here rather than inside the
            // door, because the seam belongs to the tenant and the door is one
            // of possibly several listeners.
            return new OpenDoor(door, claimable.wake(door::workAppeared));
        });
    }

    /**
     * The same, for a tenant already serving: what it was brought up with is
     * read back from where its bring-up left it.
     *
     * <p>A door that will not open is not the tenant failing — its HTTP door
     * and its records are serving — so it is said once and asked again on a
     * later pass.
     */
    private void openTheDoorLater(String code) {
        cloud.jengu.dbo.auth.TenantAuthority authority = authorities.get(code);
        cloud.jengu.dbo.runner.transport.LaneVerbService verbs = verbServices.get(code);
        cloud.jengu.dbo.runner.InProcessWakeups claimable = wakeups.get(code);
        if (authority == null || verbs == null || claimable == null) {
            return;
        }
        try {
            openTheDoorIfWanted(code, authority, verbs, claimable);
        } catch (RuntimeException notOpened) {
            if (reportedFailures.add(code + ":stream door:" + notOpened)) {
                LOG.warn("tenant {}: its door on the stream did not open, and is tried again "
                        + "on a later pass", code, notOpened);
            }
        }
    }

    /**
     * Asks a serving tenant again whether it wants a door, at most every
     * {@link #DOOR_LOOK_MILLIS}: an enrolment written through another node
     * reaches this one only through the records.
     */
    private void lookForADoor(String code) {
        if (substrate == null || doors.containsKey(code)) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = doorLooked.get(code);
        if (last != null && now - last < DOOR_LOOK_MILLIS) {
            return;
        }
        doorLooked.put(code, now);
        openTheDoorLater(code);
    }
    /** And its replication surface. */
    private final Map<String, String> replicationContexts =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, java.util.List<cloud.jengu.dbo.sync.ContentSyncEngine>> syncEngines =
            new ConcurrentHashMap<>();
    /** Where a tenant's runs are written: the engine, under the policy decorator. */
    private final Map<String, ObjectStore> runStores = new ConcurrentHashMap<>();
    /** What went wrong for a tenant that is not serving, and whose problem it is. */
    private final Map<String, Trouble> trouble = new ConcurrentHashMap<>();
    /** The tenant this deployment's own history lives in. */
    private volatile String managementCode;
    /**
     * The step codes the DEPLOYMENT declared, held so the sweep can see a
     * tenant claiming one.
     *
     * <p>Kept here rather than read from the management runtime each pass
     * because the invariant has to hold from the first sweep, and the first
     * sweep can run before anything would have read that tenant's store. It is
     * set where the management tenant is declared, which is the one place a
     * deployment says what it performs.
     */
    private volatile Set<String> fleetStepCodes = Set.of();
    /**
     * The steps the deployment REQUIRES, which a tenant may not decline.
     *
     * <p>Held beside the codes because declining one is the refusal that gives
     * decision three its teeth: an agreement signed by joining is not an
     * agreement if a tenant can write one line and be out of it.
     */
    private volatile Set<String> requiredStepCodes = Set.of();
    /** The declarations themselves, which the register is a reading of. */
    private volatile List<TenantSpec.FleetStep> declaredFleetSteps = List.of();
    /** The jurisdictions as the last pass read them, from every declaration at once. */
    private volatile ZoneTree zones = ZoneTree.of(List.of());
    /** The tenants that declare themselves the provider's partners, as the last pass read them. */
    private volatile Set<String> partners = Set.of();
    /**
     * The substrate each declared fleet step's queue lives on, by step code.
     *
     * <p>Several steps may share one, so the pools behind these are shared
     * too — placement is what a deployment turns to trade connection cost
     * against isolation, and it would not be a dial if naming one substrate
     * twice opened two.
     */
    private final Map<String, javax.sql.DataSource> stepSubstrates = new ConcurrentHashMap<>();
    /**
     * The one observer that offers every tenant's work to the step that
     * performs it. Null where the deployment declares no fleet step, which is
     * every deployment that has not asked for one.
     */
    private volatile cloud.jengu.dbo.stream.StepJoiner joiner;
    /**
     * One consumer per substrate, built when the first bean for a step on it
     * arrives.
     *
     * <p>Keyed by substrate and not by step, because a consumer serves every
     * step its substrate carries and two of them on one database would each
     * dequeue the other's work. Built lazily for the same reason the joiner is
     * built at all: a listener connection and a pool are what a consumer
     * costs, and a deployment that declares a step nothing here performs
     * should not pay them.
     */
    private final Map<String, cloud.jengu.dbo.stream.StepConsumer> consumers =
            new ConcurrentHashMap<>();
    /**
     * The beans this deployment performs with, by step, whether or not the
     * step they name is declared yet.
     */
    private final Map<String, Offered> offered = new ConcurrentHashMap<>();
    /**
     * How a lane into each tenant is built, kept so work performed for the
     * fleet can be reported back through it.
     *
     * <p>The SAME factory the tenant's own doors are built from, and that is
     * the whole of step six: an outcome arriving from a fleet consumer passes
     * the rules a report on a lane passes — whether this step may be closed by
     * a machine, whether a report is in order, who is recorded as having
     * performed it. A writeback with a path of its own would be a second
     * opinion about all three.
     */
    private final Map<String, cloud.jengu.dbo.runner.transport.Lanes> laneFactories =
            new ConcurrentHashMap<>();
    /** Where each tenant's ask-to-apply door is mounted, for the same teardown. */
    private final Map<String, String> configurationContexts = new ConcurrentHashMap<>();
    /** Where each tenant's door for letting overrides go is mounted, likewise. */
    private final Map<String, String> overridesContexts = new ConcurrentHashMap<>();
    /** Where each tenant's configuration repository is served, likewise. */
    private final Map<String, String> repositoryContexts = new ConcurrentHashMap<>();
    /** Each serving tenant's working key, as its bring-up resolved it. */
    private final Map<String, WorkingKeys.Held> workingKeys = new ConcurrentHashMap<>();

    /** A serving tenant whose working key is held elsewhere, and when it last unwrapped. */
    private record HeldElsewhere(cloud.jengu.dbo.core.api.ObjectStore identities,
            KeyWrapper wrapper, java.time.Instant checked) {
    }

    private final Map<String, HeldElsewhere> heldElsewhere = new ConcurrentHashMap<>();

    /** How long a working key held elsewhere is trusted unwrapped before it is asked again. */
    private volatile java.time.Duration workingKeyRecheck = java.time.Duration.ofMinutes(15);

    /** The service account token an owner's Vault takes from this deployment. */
    private volatile Path serviceAccountToken =
            Path.of("/var/run/secrets/kubernetes.io/serviceaccount/token");

    /**
     * How long a tenant whose working key is held elsewhere keeps serving on
     * it before the key is asked for again — the longest a revoked key leaves
     * the tenant up.
     */
    public void workingKeyRecheck(java.time.Duration every) {
        this.workingKeyRecheck = every;
    }

    /** The token this deployment presents to a Vault its tenants' owners run. */
    public void serviceAccountToken(Path token) {
        this.serviceAccountToken = token;
    }

    /** The deployment's Vault, where its tenants' secrets are unwrapped; null for none. */
    private volatile VaultTransit vault;

    /**
     * The Vault this deployment unwraps its tenants' secrets through: the
     * only one the store reaches, whatever a file of secrets says.
     */
    public void vault(VaultTransit vault) {
        this.vault = vault;
    }

    /** Each tenant's owner's configuration, where it declares one: one apply at a time. */
    private final Map<String, ConfigurationHandler.Owners> owners = new ConcurrentHashMap<>();
    /** One per tenant whose face delivers notifications; closed when the tenant goes. */
    private final Map<String, java.util.List<AutoCloseable>> activityCloseables =
            new ConcurrentHashMap<>();
    /** How often a tenant's dispatcher looks again when it last found nothing. */
    private static final java.time.Duration SUBSCRIPTION_POLL = java.time.Duration.ofSeconds(1);
    /** What runs at each point of a tenant's life, and which tenants each is for. */
    private final TenantActivities activities = new TenantActivities();
    /** Who is watching which of a tenant's streams. */
    private final TenantObservations observations = new TenantObservations();
    /**
     * Somebody told when a tenant reaches a point, the filter that selected
     * them, and which reach of each tenant they were last told of.
     */
    private record Listening(TenantPoint point, org.osgi.framework.Filter filter, String name,
            TenantLifecycleListener listener, Map<String, Long> told) {
    }

    /** Who is told when a tenant reaches a point. */
    private final java.util.List<Listening> lifecycleListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Which points each serving tenant has reached, each by the reach it was:
     * what a listener arriving later is told of, and what keeps one told of a
     * reach from being told of it twice.
     */
    private final Map<String, Map<TenantPoint, Long>> reachedAt = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong reaches =
            new java.util.concurrent.atomic.AtomicLong();
    /** What each served tenant published about itself, for the later points. */
    private final Map<String, TenantFacts> publishedFacts = new ConcurrentHashMap<>();
    /** Tenants whose index is stale because a reindex did not finish. */
    private final StaleIndexes staleIndexes = new StaleIndexes();
    /** Which refused declarations have already been reported. */
    private final Refusals refusals = new Refusals();

    /** A tenant that is not serving, and why — the reason a card has to carry. */
    private record Trouble(cloud.jengu.dbo.work.Failure failure, String reason) {}

    /**
     * What a serving tenant is still owed, by step, until each one takes.
     *
     * <p>Kept apart from the bring-up because what follows publication cannot
     * be undone by rolling back: the tenant's doors are open and somebody may
     * already be writing through them.
     */
    private final Map<String, Map<String, Runnable>> owed = new ConcurrentHashMap<>();

    /**
     * A step taken once the tenant is serving, which degrades it rather than
     * taking it down when it fails.
     *
     * <p>A step after publication that threw used to unwind the whole
     * bring-up — surfaces, streams, the pool — under a tenant whose doors had
     * already answered, so a client that had started saw its tenant vanish
     * and its writes with it. Now the step is owed: the tenant is reported
     * degraded with the reason beside it, keeps every door, and the step is
     * tried again on each scan until it takes.
     */
    private void owe(String code, String step, Runnable act) {
        try {
            act.run();
        } catch (RuntimeException | LinkageError failed) {
            owed.computeIfAbsent(code, ignored -> new java.util.concurrent.ConcurrentSkipListMap<>())
                    .put(step, act);
            stillOwed(code, step, failed);
        }
    }

    /** Tries again whatever a serving tenant is still owed. */
    private void settleWhatIsOwed(String code) {
        Map<String, Runnable> steps = owed.get(code);
        if (steps == null) {
            return;
        }
        for (Map.Entry<String, Runnable> step : List.copyOf(steps.entrySet())) {
            try {
                step.getValue().run();
                steps.remove(step.getKey());
                reportedFailures.removeIf(k -> k.startsWith(code + ":" + step.getKey() + ":"));
                LOG.info("tenant {} is no longer owed {}", code, step.getKey());
            } catch (RuntimeException | LinkageError failed) {
                stillOwed(code, step.getKey(), failed);
            }
        }
        if (steps.isEmpty()) {
            owed.remove(code, steps);
        }
    }

    private void stillOwed(String code, String step, Throwable failed) {
        trouble.put(code, new Trouble(cloud.jengu.dbo.work.Failure.of(failed),
                "serving, and still owed " + step + ": " + withItsCauses(failed)));
        if (reportedFailures.add(code + ":" + step + ":" + failed)) {
            LOG.warn("tenant {} is serving and degraded: {} did not complete, and is retried "
                    + "on every scan until it does", code, step, failed);
        }
    }

    /**
     * A failure as somebody outside this process needs to read it: the
     * exception and what it was caused by. A wrapper names where it happened
     * and only its cause says what happened — "provisioning failed" is true
     * of a database that refused another connection and of one that does
     * not exist, which want different hands.
     */
    private static String withItsCauses(Throwable failure) {
        StringBuilder said = new StringBuilder(String.valueOf(failure));
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<>());
        seen.add(failure);
        for (Throwable cause = failure.getCause(); cause != null && seen.add(cause);
                cause = cause.getCause()) {
            said.append(" — caused by ").append(cause);
        }
        return said.toString();
    }
    private volatile long lastSweepMillis;
    /** How long the reconciler's rounds are apart, once started; a second until then. */
    private volatile long roundMillis = 1_000;
    /** How often the reconciler sweeps every tenant's retention. */
    private static final java.time.Duration RETENTION_EVERY = java.time.Duration.ofHours(1);
    /** When each tenant's retention last swept here, whoever asked for it. */
    private final Map<String, java.time.Instant> lastSwept = new ConcurrentHashMap<>();
    private volatile Thread scanner;
    private volatile Thread reconciler;
    /**
     * What drives the joiner. Null in a deployment that declares no fleet
     * step, which is every deployment that has not asked for one.
     */
    private volatile Thread joining;
    private volatile boolean running;

    /**
     * Set once, when the node is being taken down.
     *
     * <p>Distinct from {@code running}, which says the loops are turning. A
     * round asked for directly — a test does, a bring-up does — has to work
     * whether or not the loops were ever started, so a drain cannot ask that
     * question. What it may ask is whether the pools it is reading through are
     * about to be closed.
     */
    private volatile boolean closing;

    /**
     * §13 authority wiring: when present, every tenant gets its own OIDC
     * authority at {@code /t/<code>/oidc} and the store surface accepts only
     * that authority's tokens. issuerBase null → derived from the serving
     * address (deployment config, like the REST baseUrl).
     */
    /**
     * §16.2: the upstream broker + subject identifier system are ZONE-scoped
     * values (single-zone deployments pass them here; the zone overlay
     * promotes their source without changing this shape).
     */
    public record AuthorityConfig(byte[] kek, String issuerBase,
            cloud.jengu.dbo.auth.IdentityHub.Upstream upstream, String subjectSystem,
            Map<String, String> brokerSecrets) {
        public AuthorityConfig(byte[] kek, String issuerBase) {
            this(kek, issuerBase, null, null, Map.of());
        }

        public AuthorityConfig(byte[] kek, String issuerBase,
                cloud.jengu.dbo.auth.IdentityHub.Upstream upstream, String subjectSystem) {
            this(kek, issuerBase, upstream, subjectSystem, Map.of());
        }
    }

    public TenantRuntimeManager(Path directory, TenantDatabaseProvisioner provisioner,
            String host, int port, Listener listener) {
        this(directory, provisioner, host, port, listener, null);
    }

    public TenantRuntimeManager(Path directory, TenantDatabaseProvisioner provisioner,
            String host, int port, Listener listener, AuthorityConfig authorityConfig) {
        this(directory, provisioner, host, port, listener, authorityConfig,
                FhirVersions.installed());
    }

    public TenantRuntimeManager(Path directory, TenantDatabaseProvisioner provisioner,
            String host, int port, Listener listener, AuthorityConfig authorityConfig,
            FhirVersions versions) {
        this(directory, provisioner, host, port, listener, authorityConfig, versions,
                cloud.jengu.dbo.core.process.Steps.installed());
    }

    /**
     * @param versions what this container can serve. The container passes the
     *                 service registry's view, which changes as face bundles
     *                 come and go; the constructors above ask the classpath,
     *                 which is what a test or a single-jar assembly has.
     * @param steps    the step catalogue this container knows, against which
     *                 the spec's {@code mandatorySteps} classify incidents —
     *                 same two sources as {@code versions}: the registry in
     *                 the container, the classpath on a plain JVM.
     */
    public TenantRuntimeManager(Path directory, TenantDatabaseProvisioner provisioner,
            String host, int port, Listener listener, AuthorityConfig authorityConfig,
            FhirVersions versions, cloud.jengu.dbo.core.process.Steps steps) {
        this(directory, provisioner, host, port, listener, authorityConfig, versions, steps,
                null);
    }

    /**
     * The same runtime, on a server somebody else is already running.
     *
     * <p>Every surface this runtime mounts — the records door, a tenant's own
     * authority, provisioning, the step surface, maintenance, erasure,
     * content, the ops readouts — goes on one {@link HttpServer} through
     * {@code createContext}. That is the only thing a host has to fill, so a
     * host with a web tier of its own supplies an {@code HttpServer} backed by
     * it and every surface arrives there at once. Nothing below this line
     * knows the difference, which is the point: a surface written against the
     * servlet API would be a second implementation of a door that already
     * exists.
     *
     * <p><b>A supplied server is not bound, started or stopped here.</b> It
     * arrives however the host made it, and the host takes it away. What this
     * runtime does to it is add contexts and remove them.
     *
     * <p>The port is then the declared one rather than a bound one, because a
     * server standing in for somebody else's web tier has no address to
     * report and the port the outside world reaches is a fact only the host
     * has.
     *
     * @param shared the server to mount on, or null to bind one of this
     *               runtime's own on {@code host:port} — which is what the
     *               serving distribution does and what every test that names
     *               a port has always done
     */
    public TenantRuntimeManager(Path directory, TenantDatabaseProvisioner provisioner,
            String host, int port, Listener listener, AuthorityConfig authorityConfig,
            FhirVersions versions, cloud.jengu.dbo.core.process.Steps steps,
            HttpServer shared) {
        this.versions = versions;
        this.steps = steps;
        this.authorityConfig = authorityConfig;
        this.directory = directory;
        this.provisioner = provisioner;
        this.host = host;
        this.listener = listener != null ? listener : new Listener() {
            @Override
            public void tenantUp(TenantRuntime runtime) {
            }

            @Override
            public void tenantDown(String code) {
            }
        };
        this.declaredPort = port;
        this.ownsServer = shared == null;
        HttpServer server;
        if (shared != null) {
            server = shared;
        } else {
            try {
                server = HttpServer.create(new InetSocketAddress(host, port), 0);
            } catch (IOException e) {
                // "Address already in use" with no address in it is the least
                // useful sentence a bring-up can end on: the whole runtime fails to
                // start, and what a reader needs is which port and who is likely
                // holding it — commonly a second dbo on the same box.
                throw new UncheckedIOException(host + ":" + port + " could not be bound, so this "
                        + "runtime serves nothing. Something else is on that port — another dbo, "
                        + "or an application embedding one.", e);
            }
            // A thread per request, dead afterwards. Surfaces still clear what
            // a request bound, because a host's server is a pool and a door
            // that is safe only on this executor is safe by accident.
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }
        // Every surface goes through this, so a tenant's doors answer 503
        // until it is published as serving — whichever part of a bring-up
        // mounted them, including the parts written after this line.
        this.sharedServer = new DoorsOpenWhenServing(server, runtimes::containsKey);
        if (authorityConfig != null && authorityConfig.upstream() != null) {
            String hubBase = authorityConfig.issuerBase() != null
                    ? authorityConfig.issuerBase()
                    : "http://" + host + ":" + port();
            identityHub = new cloud.jengu.dbo.auth.IdentityHub(authorityConfig.upstream(),
                    authorityConfig.subjectSystem(), hubBase, "/hub", 28_800);
            sharedServer.createContext("/hub", identityHub);
        }
        registerOwnActivities();
    }

    /**
     * dbo's own provisioning, registered the way anybody else's would be.
     *
     * <p>Subscription dispatching used to be performed here unconditionally,
     * and a face root and a projection keep their records in the definitions
     * domain rather than the face's — so it polled a relation that does not
     * exist in their databases, once a second, for the life of the deployment.
     * Nothing said so: the poll loop swallowed the failure, and the only trace
     * was the database's own error log.
     *
     * <p>The condition is now stated where the activity is, which is the point
     * of the mechanism. An activity that applies to every tenant says nothing
     * here and means it; this one does not apply to every tenant, and now says
     * which.
     */
    /**
     * Adds a listener for a point, with the filter saying which tenants it is
     * for, or null for every tenant.
     *
     * <p>The filter is parsed here rather than where it is first consulted:
     * one nobody could parse would otherwise match nothing, quietly, for the
     * life of the deployment.
     */
    public void addLifecycleListener(TenantPoint point, String target, String name,
            TenantLifecycleListener listener) {
        org.osgi.framework.Filter filter = null;
        if (target != null && !target.isBlank()) {
            try {
                filter = org.osgi.framework.FrameworkUtil.createFilter(target);
            } catch (org.osgi.framework.InvalidSyntaxException e) {
                throw new IllegalArgumentException(
                        name + ": the target filter cannot be parsed: " + target, e);
            }
        }
        Listening listening = new Listening(point, filter, name, listener,
                new ConcurrentHashMap<>());
        lifecycleListeners.add(listening);
        // TOLD OF EVERY TENANT ALREADY PAST ITS POINT, as if it had been here
        // when each reached it. A listener is registered when its bundle or
        // its application gets round to it, and the management tenant comes
        // up inside the runtime's own start, before any application has: a
        // listener told only from now on would never hear of it, and the
        // silence looks like working.
        for (Map.Entry<String, Map<TenantPoint, Long>> tenant : reachedAt.entrySet()) {
            Long reach = tenant.getValue().get(point);
            TenantFacts facts = publishedFacts.get(tenant.getKey());
            if (reach != null && facts != null) {
                tell(listening, point, facts, reach);
            }
        }
    }

    /** Stops telling a listener anything: its bundle went, or its application stopped. */
    public void removeLifecycleListener(TenantLifecycleListener listener) {
        lifecycleListeners.removeIf(listening -> listening.listener() == listener);
    }

    /**
     * The page every tenant's people sign in on, asked for on each sign-in.
     * Read through a field rather than handed to each tenant as it comes up,
     * so a page arriving after a tenant serves is drawn there too.
     */
    public void loginPage(java.util.function.Supplier<cloud.jengu.dbo.auth.LoginPage> page) {
        this.loginPage = page;
    }

    private volatile java.util.function.Supplier<cloud.jengu.dbo.auth.LoginPage> loginPage =
            () -> cloud.jengu.dbo.auth.LoginPage.BARE;

    /**
     * What the application adds to every tenant's claims about a person, and
     * how large those claims may grow. Read through fields, as the page is,
     * so a contributor arriving while tenants serve is asked from then on.
     */
    public void userClaims(java.util.function.Supplier<cloud.jengu.dbo.auth.UserClaims> claims,
            int maxBytes) {
        this.userClaims = claims;
        this.claimsMaxBytes = maxBytes;
    }

    private volatile java.util.function.Supplier<cloud.jengu.dbo.auth.UserClaims> userClaims =
            () -> null;
    private volatile int claimsMaxBytes = 4096;

    /** Registers an observer of one of a tenant's streams. */
    public void addObserver(TenantDomain domain, String consumer, String target, String name,
            TenantObserver observer) {
        observations.register(domain, consumer, target, name, observer);
    }

    /** What a tenant publishes about itself, once it is up. */
    public java.util.Optional<TenantFacts> factsOf(String code) {
        return java.util.Optional.ofNullable(publishedFacts.get(code));
    }

    /**
     * How to be told that one of a tenant's runs became claimable.
     *
     * <p>For a host that embeds this store in its own JVM and builds its own
     * lanes — the embedded shape, where there is no substrate between the
     * store and the runner and so nothing to carry a wake-up. It hands what
     * comes back to {@code Lane.inProcess}, and its runner stops waiting out
     * its tick.
     *
     * <p>Empty for a tenant that is not up. What arrives through it is a nudge
     * and never work: the taker still polls and claims, because the claim race
     * is what decides who gets a run.
     */
    public java.util.Optional<cloud.jengu.dbo.runner.Wakeups> wakeupsFor(String code) {
        return java.util.Optional.ofNullable(wakeups.get(code));
    }

    /**
     * Tells whoever selected this tenant that it reached a point.
     *
     * <p>A listener that throws is named and the rest still run, and none of
     * it stops the tenant: what a listener does is its author's business, and
     * a deployment an absent listener can take down is the worse trade — the
     * same answer mandatory steps already gives.
     */
    private void reached(TenantPoint point, TenantFacts facts) {
        // Recorded before anybody is told, so a listener arriving while this
        // runs is told of it by its own arrival if not by this.
        long reach = reaches.incrementAndGet();
        reachedAt.computeIfAbsent(facts.code(), code -> new ConcurrentHashMap<>())
                .put(point, reach);
        for (Listening listening : lifecycleListeners) {
            if (listening.point() == point) {
                tell(listening, point, facts, reach);
            }
        }
    }

    /**
     * One listener told of one reach of one tenant, once: whichever of its
     * arrival and the reach comes second tells it, and the other finds it
     * told. A tenant brought up again is a new reach, and is told again.
     */
    @SuppressWarnings("unchecked")
    private void tell(Listening listening, TenantPoint point, TenantFacts facts, long reach) {
        if (listening.filter() != null
                && !listening.filter().matches((Map<String, ?>) facts.properties())) {
            return;
        }
        synchronized (listening) {
            Long told = listening.told().get(facts.code());
            if (told != null && told >= reach) {
                return;
            }
            listening.told().put(facts.code(), reach);
        }
        try {
            listening.listener().reached(point, facts);
        } catch (RuntimeException e) {
            LOG.warn("tenant {}: listener {} failed at {}",
                    facts.code(), listening.name(), point.spelling(), e);
        }
    }

    /**
     * Whether this tenant keeps any records in its face's record domain.
     *
     * <p>Asked of the registrations rather than inferred from the spec, and
     * the difference is not academic: the first version of this test was
     * {@code faceRoot || a face dependency}, which looked like the answer and
     * was not. A tenant holding only definitional types keeps them in the
     * definitions domain whatever kind of tenant it is — which is true of a
     * ZONE, and a zone is neither a face root nor face-dependent. It went on
     * erroring after the defect was supposedly fixed.
     *
     * <p>The registrations already carry the domain each type lands in, so
     * this stops guessing and reads it, and stays right for a kind of tenant
     * nobody has invented yet.
     */
    static boolean holdsRecordsInFaceDomain(
            java.util.List<cloud.jengu.dbo.core.api.TypeRegistration> registrations,
            String recordDomain) {
        return registrations.stream()
                .anyMatch(registration -> recordDomain.equals(registration.domain()));
    }

    /**
     * dbo's own activities, declared on the same terms as anybody else's.
     *
     * <p>Every one of these carried its condition inline before, written at
     * the site that mounted it and derived from the spec's shape — except the
     * first, which carried none at all and is the defect this mechanism was
     * built for. Saying them here is what makes the composition root stop
     * asking what kind of tenant it is holding.
     *
     * <p>Registered once, at construction, so an activity closes over nothing
     * per-tenant: everything it acts on arrives in the
     * {@link TenantActivities.Provisioned} it is handed. That is not tidiness
     * — an activity that could reach a local of the bring-up would be deriving
     * its own applicability again, by another route.
     */
    private void registerOwnActivities() {
        activities.register(TenantPoint.DISPATCH,
                "(" + TenantFacts.HOLDS_RECORDS_IN_FACE_DOMAIN + "=true)",
                "subscription dispatch",
                tenant -> tenant.store().dispatchNotifications(
                                new PgChangeFeed(tenant.dataSource(), tenant.recordDomain()),
                                tenant.dataSource(), SUBSCRIPTION_POLL.toMillis(),
                                watches.get(tenant.facts().code()))
                        .orElse(null));

        // Asking to be forgotten. Its own door and its own scope, beside
        // maintenance rather than inside it: archiving and reshaping are
        // things done to the store, and an erasure is an act performed for
        // somebody that has to leave a run behind.
        activities.register(TenantPoint.SURFACES,
                "(&(" + TenantFacts.HAS_VAULT + "=true)("
                        + TenantFacts.HAS_AUTHORITY + "=true))",
                "the erasure door",
                tenant -> {
                    String code = tenant.facts().code();
                    String erasurePath = "/t/" + code + "/erasure";
                    cloud.jengu.dbo.pdi.PersonVault vault = tenant.vault();
                    cloud.jengu.dbo.work.Runs erasureRuns =
                            new cloud.jengu.dbo.work.Runs(runStores.get(code));
                    erasureContexts.put(code, erasurePath);
                    sharedServer.createContext(erasurePath, new ErasureHandler(tenant.authority(),
                            new PersonErasure(vault, erasureRuns),
                            // A reference names a RECORD and an erasure
                            // destroys a PERSON, and they are not the same
                            // thing: a human held as a Person and a Patient is
                            // spoken about by two records and has one key. So
                            // the reference is resolved through the vault, and
                            // erasing by either record reaches the whole human
                            // — which is what the promise says happens and,
                            // while a person was a row, did not.
                            reference -> {
                                int slash = reference.lastIndexOf('/');
                                if (slash < 0 || slash == reference.length() - 1) {
                                    return java.util.Optional.<String>empty();
                                }
                                return vault.personOf(reference.substring(0, slash),
                                        reference.substring(slash + 1));
                            }));
                    return null;
                });

        // Letting a local override go at a place. Selected on the authority
        // alone and refusing per request away from a place, because a tenant
        // becomes a place after its surfaces are up, so being one is not a
        // fact it has published by then.
        activities.register(TenantPoint.SURFACES,
                "(" + TenantFacts.HAS_AUTHORITY + "=true)",
                "the door that lets a local override go",
                tenant -> {
                    String code = tenant.facts().code();
                    String overridesPath = "/t/" + code + "/overrides";
                    overridesContexts.put(code, overridesPath);
                    sharedServer.createContext(overridesPath, new OverridesHandler(
                            tenant.authority(), tenant.runtime().engine(),
                            () -> places.contains(code),
                            () -> syncEngines.getOrDefault(code, java.util.List.of()),
                            new cloud.jengu.dbo.work.Runs(runStores.get(code))));
                    return null;
                });

        // The tenant's configuration repository, over git. Selected on the
        // authority and answering per request only where the tenant takes its
        // owner's configuration, which a hot change can declare later.
        activities.register(TenantPoint.SURFACES,
                "(" + TenantFacts.HAS_AUTHORITY + "=true)",
                "the door to the tenant's configuration repository",
                tenant -> {
                    String code = tenant.facts().code();
                    String repositoryPath = "/t/" + code + "/configuration.git";
                    repositoryContexts.put(code, repositoryPath);
                    sharedServer.createContext(repositoryPath,
                            new ConfigurationRepositoryHandler(tenant.authority(),
                                    tenantDataSources.get(code), code,
                                    () -> owners.get(code),
                                    () -> runtime(code).map(TenantRuntime::spec)
                                            .map(TenantSpec::configuration)
                                            .map(TenantSpec.Configuration::ref)
                                            .orElse(null)));
                    return null;
                });

        // Content held whole, over the wire. The store keeps it and an archive
        // carries it; without a door none of that is reachable from outside
        // this process, which is a capability built and unreachable rather
        // than one that is missing.
        activities.register(TenantPoint.SURFACES,
                "(" + TenantFacts.HAS_AUTHORITY + "=true)",
                "the blob door",
                tenant -> {
                    String code = tenant.facts().code();
                    String blobPath = "/t/" + code + "/blob";
                    // Remembered like every other door, because a tenant that
                    // is rebuilt comes back through here: a path left
                    // registered refuses the second registration and the whole
                    // bring-up fails, having served perfectly the first time.
                    blobContexts.put(code, blobPath);
                    sharedServer.createContext(blobPath,
                            new BlobHandler(tenant.guard(), tenant.runtime().blobs(), blobPath,
                                    run -> !cloud.jengu.dbo.work.WorkModel.authoredElsewhere(run)
                                            && new cloud.jengu.dbo.work.Runs(runStores.get(code))
                                                    .byKey(run).isPresent()));
                    return null;
                });

        // What the deployment's steps open of a tenant's data, and the account
        // kept against it, read by the tenant under the scope it authorises a
        // register with — so for a tenant with an authority, which is the only
        // kind that can say who is asking. Derived on every ask, from the same
        // methods the joiner acts on, so the door cannot disagree with what
        // happens.
        activities.register(TenantPoint.SURFACES,
                "(" + TenantFacts.HAS_AUTHORITY + "=true)",
                "the register door",
                tenant -> {
                    String code = tenant.facts().code();
                    String registerPath = "/t/" + code + "/register";
                    registerContexts.put(code, registerPath);
                    sharedServer.createContext(registerPath, new RegisterHandler(
                            tenant.authority(), () -> registerOf(code), registerPath,
                            (digests, purposes, by) -> authoriseRegister(code, digests,
                                    purposes, by)));
                    return null;
                });

        // Identification. Beside erasure rather than inside maintenance, and
        // for the same reason erasure is: identifying somebody is an act
        // performed for a person, not something done to the store.
        //
        // For a tenant that declares a type to hold identities. Without one
        // there is nothing to resolve against, and a door answering "no
        // candidates" for every claim would be a surface reporting emptiness
        // as an answer.
        activities.register(TenantPoint.SURFACES,
                "(&(" + TenantFacts.HOLDS_IDENTITIES + "=true)("
                        + TenantFacts.HAS_AUTHORITY + "=true))",
                "the identification door",
                tenant -> {
                    String code = tenant.facts().code();
                    String identityPath = "/t/" + code + "/identity";
                    sharedServer.createContext(identityPath, new IdentityHandler(
                            tenant.authority(), tenant.runtime().engine(), identityPath,
                            identityTypeOf(tenant.spec()), tenant.vault()));
                    identityContexts.put(code, identityPath);
                    return null;
                });

        // Provisioning. What the spec can be wrong about the spec already
        // refused — a declaration naming scim without the vault its
        // enumeration reads or the person types its mapping writes does not
        // parse — so the only condition left here is the one no file can
        // answer: whether this deployment configured an authority.
        activities.register(TenantPoint.SURFACES,
                "(&(" + TenantFacts.HAS_SCIM + "=true)("
                        + TenantFacts.HAS_AUTHORITY + "=true))",
                "the provisioning door",
                tenant -> {
                    String code = tenant.facts().code();
                    String scimPath = "/t/" + code + "/scim/v2";
                    sharedServer.createContext(scimPath, new cloud.jengu.dbo.scim.ScimHandler(
                            tenant.authority(), tenant.runtime().engine(), tenant.vault(),
                            tenant.spec().scim().system(), scimPath));
                    scimContexts.put(code, scimPath);
                    return null;
                });

        // And the other half of that condition, which is an activity rather
        // than an omission on purpose.
        //
        // A tenant that declared this door and cannot be given one used to be
        // refused its whole bring-up. Serving without the door and saying
        // nothing would be worse than that; serving WITH it said is better
        // than both, and is the trade the mandatory steps already made —
        // turning a degradation into an outage is the worse of the two.
        //
        // So this exists to fail. Its failure is reported once, by name,
        // against the tenant, which goes on serving everything else it
        // declared; it clears when the deployment is given an authority.
        activities.register(TenantPoint.SURFACES,
                "(&(" + TenantFacts.HAS_SCIM + "=true)("
                        + TenantFacts.HAS_AUTHORITY + "=false))",
                "the provisioning door, undeliverable",
                tenant -> {
                    throw new IllegalStateException(tenant.facts().code() + ": scim is "
                            + "declared and this deployment has no authority for the tenant. "
                            + "Scim's tokens are the authority's, so the door is not mounted "
                            + "and provisioning cannot reach this tenant — everything else it "
                            + "declared is being served");
                });

        // Work asked for from inside this process: the step door's act
        // without the door, for a tenant that declares steps whether or not
        // it has an authority to guard a door with.
        activities.register(TenantPoint.SURFACES,
                "(" + TenantFacts.HAS_STEPS + "=true)",
                "starting work in process",
                tenant -> {
                    String code = tenant.facts().code();
                    java.util.function.Function<String, java.util.Optional<String>> rendered =
                            id -> {
                                cloud.jengu.dbo.rest.WorkSurface work =
                                        tenant.runtime().endpoint().workSurface;
                                return work == null ? java.util.Optional.empty() : work.read(id);
                            };
                    starters.put(code, new StepSurface(bearer -> java.util.Optional.empty(),
                            tenant.laneRuns(), tenant.runtime().store(),
                            tenant.runtime().engine(), tenant.spec().steps(),
                            "/t/" + code + "/run", true, code, offeredAtDoors, rendered));
                    return () -> starters.remove(code);
                });

        // The steps that start themselves, over the starter above: on a clock,
        // through the scheduler; their runs under the tenant's system run.
        activities.register(TenantPoint.SURFACES,
                "(" + TenantFacts.HAS_STEPS + "=true)",
                "steps that start themselves",
                tenant -> {
                    String code = tenant.facts().code();
                    boolean place = places.contains(code);
                    // Held wherever a step declares when it starts, even one
                    // that starts elsewhere, so a cadence redeclared to start
                    // here is taken where the tenant stands.
                    if (selfStartingSteps(tenant.spec()).stream()
                            .allMatch(step -> step.starts() == null)) {
                        return null;
                    }
                    SelfStarting starting = new SelfStarting(code, tenant.dataSource(),
                            tenant.laneRuns(), starters.get(code),
                            selfStartingSteps(tenant.spec()), place,
                            // Asked for only when a clock opens: a tenant
                            // whose steps start on changes alone holds no
                            // pool for one.
                            (t, database, tick) -> stepScheduler.open(t,
                                    provisioner.schedules(tenant.spec(), database), tick),
                            java.time.Clock.systemUTC(),
                            (type, id) -> tenant.runtime().engine().get(type, id)
                                    .map(cloud.jengu.dbo.core.api.StoredObject::payload),
                            (step, id) -> tenant.runtime().engine().count(tenant.runtime()
                                    .store().narrow(step.starts().type(),
                                            asked(code, step)).idEquals(id)) > 0)
                            .open();
                    selfStarting.put(code, starting);
                    StepWatches watching = watches.get(code);
                    if (watching != null) {
                        watching.attach(starting);
                    }
                    // Read and steered at its own door where the tenant has an
                    // authority to guard one; in process through the manager
                    // where it has none.
                    String stepsPath = "/t/" + code + "/steps";
                    boolean mounted = tenant.authority() != null;
                    if (mounted) {
                        sharedServer.createContext(stepsPath, new StepsSurface(
                                tenant.authority()::validate, starting, starters.get(code)));
                    }
                    return () -> {
                        if (mounted) {
                            sharedServer.removeContext(stepsPath);
                        }
                        selfStarting.remove(code, starting);
                        starting.close();
                    };
                });

        // Work as the way in. A tenant that declares no steps offers no such
        // door — the surface exists because something was declared, never as a
        // default somebody has to remember to close.
        activities.register(TenantPoint.SURFACES,
                "(&(" + TenantFacts.HAS_STEPS + "=true)("
                        + TenantFacts.HAS_AUTHORITY + "=true))",
                "the step door",
                tenant -> {
                    String code = tenant.facts().code();
                    String startPath = "/t/" + code + "/step";
                    String runPath = "/t/" + code + "/run";
                    // The records surface's rendering of a run, read per request:
                    // the surface is the tenant's, and so is how a run looks.
                    java.util.function.Function<String, java.util.Optional<String>> rendered =
                            id -> {
                                cloud.jengu.dbo.rest.WorkSurface work =
                                        tenant.runtime().endpoint().workSurface;
                                return work == null ? java.util.Optional.empty() : work.read(id);
                            };
                    sharedServer.createContext(startPath, new StepSurface(tenant.authority(),
                            tenant.laneRuns(), tenant.runtime().store(),
                            tenant.runtime().engine(), tenant.spec().steps(),
                            runPath, true, code, offeredAtDoors, rendered));
                    sharedServer.createContext(runPath, new StepSurface(tenant.authority(),
                            tenant.laneRuns(), tenant.runtime().store(),
                            tenant.runtime().engine(), tenant.spec().steps(),
                            runPath, false, code, offeredAtDoors, rendered));
                    stepContexts.put(code, java.util.List.of(startPath, runPath));
                    return null;
                });
    }

    /**
     * Where this deployment answers.
     *
     * <p>A server this runtime bound answers for itself, which is what makes
     * a declared port of 0 — bind anywhere, then say where — work. A supplied
     * one may have no address at all, and then the declared port stands: the
     * host knows what the outside world reaches and this runtime does not.
     */
    public int port() {
        InetSocketAddress bound = sharedServer.getAddress();
        return bound != null ? bound.getPort() : declaredPort;
    }

    public String baseUrl(String code) {
        return "http://" + host + ":" + port() + "/t/" + code + "/fhir";
    }

    public Set<String> codes() {
        return Set.copyOf(runtimes.keySet());
    }

    /**
     * A tenant's own database, for the few things that are about the storage
     * rather than about what is stored — cutting a face out of one, loading
     * one into another.
     *
     * <p>Not a general door onto a tenant's rows: everything that reads or
     * writes records goes through the store, which is where handling, policy
     * and the audit trail are. This exists because an image is bytes moved
     * below all of that, and moving them through the record path would be
     * loading a specification one row at a time.
     */
    /**
     * Where images of faces are kept, for tenants to come up from.
     *
     * <p>A mount the operator provides, like a secret: this store cuts images
     * and accepts them, and never decides where they live or how long they
     * are kept.
     */
    /**
     * Where this deployment's declarations are read from, when a host says.
     *
     * <p>Null, and it is the watched directory, which is what the serving
     * distribution has always used and what {@code dbo.tenant.dir} names.
     */
    private volatile cloud.jengu.dbo.sync.ConfigSource declaredFrom;

    /**
     * Reads what this deployment is told to serve from somewhere else.
     *
     * <p>A directory is one source among several, and the interface already
     * says which others were expected: a git repository, a mounted ConfigMap,
     * a directory, a lane from a cloud. A host that embedded this framework is
     * the next one — an application whose tenants are declared where the rest
     * of its configuration is, read the same way by every replica, rather than
     * as files on one node's disk.
     *
     * <p>It changes where the declarations are READ and nothing else. What a
     * declaration means, what applying it costs and what a partial read
     * implies stay where they are, which is what keeps five sources from
     * becoming five designs.
     *
     * <p><b>The source's own contract travels with it, and one clause of it
     * is load-bearing here:</b> a source that cannot be read throws, and never
     * answers with an empty set. Empty and unreachable are the same sentence
     * to the sweep below, and it acts on the first one — so a host whose
     * backing store blips and answers with nothing has retracted every tenant
     * on this node.
     *
     * <p>Said before {@link #start}, like the substrate and the bring-up
     * bounds. A source swapped under a running scan would make one round read
     * one deployment and the next round another.
     */
    public TenantRuntimeManager declaredFrom(cloud.jengu.dbo.sync.ConfigSource source) {
        this.declaredFrom = source;
        return this;
    }

    /**
     * The source, as it stands: what a host supplied, or the watched
     * directory.
     *
     * <p>Built per read rather than kept, because a source remembers nothing
     * itself — what a scope last agreed with is on the run, in the store,
     * where it survives a restart.
     */
    private cloud.jengu.dbo.sync.ConfigSource source() {
        cloud.jengu.dbo.sync.ConfigSource supplied = declaredFrom;
        return supplied != null ? supplied : new cloud.jengu.dbo.sync.DirectoryConfigSource(
                directory, TenantDeclarationModel.TYPE, ".json");
    }

    public TenantRuntimeManager faceImagesIn(java.nio.file.Path directory) {
        this.faceImages = directory;
        return this;
    }

    public Optional<javax.sql.DataSource> databaseOf(String code) {
        return Optional.ofNullable(tenantDataSources.get(code));
    }

    /**
     * Whether this container holds a door on the stream for the tenant: for an
     * operator asking why a participant on the substrate is or is not answered.
     */
    public boolean streamDoorOpen(String code) {
        return doors.containsKey(code);
    }

    public Optional<TenantRuntime> runtime(String code) {
        return Optional.ofNullable(runtimes.get(code));
    }

    /**
     * Brings up the tenant that records what this deployment does about the
     * others.
     *
     * <p>The managing party is <b>a tenant like the others</b> — the juridical
     * body operating the deployment, distinguished by role rather than by
     * position — so management history is ordinary records in an ordinary
     * store, inheriting authority, roles, audit, export, feeds and erasure from
     * machinery that already exists. No plane, no store outside every tenant,
     * no bespoke retention rule.
     *
     * <p>Declared by deployment configuration rather than by a file in the
     * watched directory, so <b>the scan loop that retracts tenants cannot
     * retract the thing recording retractions</b>.
     *
     * <p>A deployment whose management tenant will not come up serves nothing:
     * this throws, and that is the one failure with nowhere to be recorded —
     * it belongs in the log and the exit code.
     *
     * <p>Single-tenant deployments are not a special mode. The management
     * tenant is the tenant, and the serving sweep has one item.
     */
    public synchronized String manages(Path specFile) {
        TenantSpec spec;
        try {
            spec = TenantSpec.parse(Files.readString(specFile));
        } catch (IOException e) {
            throw new UncheckedIOException("the management tenant's spec cannot be read: "
                    + specFile, e);
        }
        workIsHandedToAProvider(spec, spec.code());
        if (!runtimes.containsKey(spec.code())) {
            bringUp(spec);
            states.put(spec.code(), TenantState.State.SERVING);
            factsOf(spec.code()).ifPresent(facts -> reached(TenantPoint.SERVING, facts));
            LOG.info("management tenant up: code={}", spec.code());
        }
        managementCode = spec.code();
        fleetStepCodes = spec.fleetSteps().stream()
                .map(TenantSpec.FleetStep::code)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        declaredFleetSteps = spec.fleetSteps();
        fleetStartsChanged();
        requiredStepCodes = spec.fleetSteps().stream()
                .filter(TenantSpec.FleetStep::required)
                .map(TenantSpec.FleetStep::code)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        provisionStepSubstrates(spec);
        // Built once the substrates are known, because what it is FOR is the
        // map from a step to where that step's work goes — and it bootstraps
        // each substrate's durable layer on the way, which is the half of
        // "a database carrying a durable bootstrap and nothing else" that the
        // module provisioning databases cannot do.
        if (!stepSubstrates.isEmpty() && joiner == null) {
            joiner = new cloud.jengu.dbo.stream.StepJoiner(stepSubstrates, this::notOfferedTo);
            // Tenants already serving when the deployment said what it
            // performs are followed now; the rest are followed as they come
            // up. A deployment declaring its steps after its tenants are up is
            // the ordinary restart order, not an edge case.
            runtimes.forEach((code, runtime) -> followForJoining(code, null));
        }
        // Beans that arrived before the declaration did. Taking them up here
        // rather than only on registration is what makes the two arrivals
        // order-independent.
        Set.copyOf(offered.keySet()).forEach(this::takeUp);
        return spec.code();
    }

    /**
     * Declaring a step prepares the substrate its queue will live on.
     *
     * <p><b>Declaring is provisioning</b>, the same way a tenant's database is
     * prepared when the tenant is declared — so a step that exists has
     * somewhere for its work to sit before any work exists, rather than a
     * joiner discovering at the first run that it has nowhere to put it.
     *
     * <p><b>A withdrawal takes nothing away.</b> A step gone from the
     * descriptor stops being performed and its substrate stays, holding
     * whatever was queued — because that work belongs to tenants who believe
     * it is being done, and a configuration change that discarded runs would
     * be the store losing work to tidy itself up. Removing the database is a
     * person's act: rare, irreversible, and theirs.
     *
     * <p>A provisioner that does not make these says so and the deployment
     * carries on without them, which is the same answer it gives for a
     * tenant's storage somebody else prepares. The steps are declared either
     * way; what is missing is where to put their work, and the joiner is what
     * will have to say so.
     */
    private void provisionStepSubstrates(TenantSpec spec) {
        for (TenantSpec.FleetStep step : spec.fleetSteps()) {
            String substrate = step.substrateName();
            try {
                stepSubstrates.put(step.code(), provisioner.stepSubstrate(substrate));
            } catch (TenantDatabaseProvisioner.NotProvisionedYet notOurs) {
                LOG.info("fleet step declared with no substrate of ours: step={} substrate={}",
                        step.code(), substrate);
            }
        }
    }

    /**
     * This tenant's work becomes visible to the step that performs it.
     *
     * <p>The WORK domain's feed, which is where runs are: a joiner reading the
     * content feed would poll a stream runs never appear in, and look exactly
     * like a deployment whose steps nobody ever asks for.
     */
    private void followForJoining(String code, TenantRuntime unused) {
        cloud.jengu.dbo.stream.StepJoiner following = joiner;
        if (following == null) {
            return;
        }
        following.follow(code, new cloud.jengu.dbo.postgres.PgChangeFeed(
                tenantDataSources.get(code), cloud.jengu.dbo.work.WorkModel.DOMAIN));
    }

    /**
     * A lane into a tenant for work the deployment performed for it.
     *
     * <p>The administrative port step six asks for, and it is administrative
     * only in who may obtain it: what comes back is an ordinary lane, entitled
     * to one step, and every verb on it is checked the way it would be for a
     * participant that had reached the tenant over a port. A consumer that
     * closed a run some other way would be the one place in this design where
     * a tenant's rules did not apply to a tenant's run.
     *
     * <p><b>The identity is the caller's</b>, not this runtime's. What
     * performed the work is an application, and a run records the performer —
     * so a deployment that stamped its own name on work a bean did would lose
     * the one field a run cannot be re-derived from. That is the lesson item
     * 031 paid for on the substrate carrier, arriving here by a different
     * road.
     */
    public java.util.Optional<cloud.jengu.dbo.runner.Lane> fleetLane(
            String tenant, String stepCode, cloud.jengu.dbo.work.Executor identity) {
        return fleetLane(tenant, Set.of(stepCode), identity);
    }

    /**
     * The same, entitled to several steps at once: one lane, and so one
     * cursor over the tenant's work, for a participant taking all of them.
     */
    java.util.Optional<cloud.jengu.dbo.runner.Lane> fleetLane(
            String tenant, Set<String> stepCodes, cloud.jengu.dbo.work.Executor identity) {
        cloud.jengu.dbo.runner.transport.Lanes factory = laneFactories.get(tenant);
        if (factory == null) {
            return java.util.Optional.empty();
        }
        // The performer as the caller while the lane is built, because the
        // lane reads its own keys as the caller's — the credential a door
        // verified. Here nothing went through a door: the processor enrolled
        // under the name it performs as, and that is whose keys these are.
        String outer = cloud.jengu.dbo.core.api.Caller.current();
        String outerFor = cloud.jengu.dbo.core.api.Caller.onBehalfOf();
        cloud.jengu.dbo.core.api.Caller.set(identity.name());
        try {
            return java.util.Optional.of(factory.laneFor(identity.name(), identity,
                    cloud.jengu.dbo.runner.Lane.Entitlement.ofSteps(
                            stepCodes.toArray(String[]::new))));
        } finally {
            if (outerFor == null) {
                cloud.jengu.dbo.core.api.Caller.set(outer);
            } else {
                cloud.jengu.dbo.core.api.Caller.setChain(outer, outerFor);
            }
        }
    }

    /**
     * The processor enrolled on this tenant, for everything at once.
     *
     * <p><b>Per tenant, which is decision two and not an implementation
     * detail.</b> A payload is sealed to an enrolled participant, so enrolling
     * once at fleet level would mean something re-seals a tenant's payload and
     * therefore holds tenant keys — which is exactly what the carrier rule
     * exists to exclude. Per tenant keeps the management tenant unable to read
     * what it moves.
     *
     * <p><b>And all at once.</b> One record per tenant covers every step on
     * that tenant's register, because enrolment being per tenant must not
     * become enrolment one step at a time: a tenant answering per step could
     * never be sure it had finished.
     *
     * <p>A tenant that declined everything is still enrolled, and that is
     * deliberate rather than sloppy — what decides whether work reaches a step
     * is the decline, checked at the join, and a record that exists and is
     * never sealed to costs nothing. Making enrolment conditional would mean a
     * tenant changing its mind had to wait for a bring-up.
     */
    private void enrolTheProcessor(TenantSpec spec) {
        Processor performing = processor;
        if (performing == null || declaredFleetSteps.isEmpty()) {
            return;
        }
        // A SECRET NOBODY HOLDS, and it has to be said or it reads as a bug.
        // This record exists to be sealed to and to have a signature checked
        // against it; the processor never signs in, because the plane its asks
        // cross carries no token — that is what the enrolment keys are for. So
        // the secret is minted, written once and forgotten, which is stronger
        // than a known one: a credential nobody holds cannot be used by
        // anybody who obtains a copy of this record.
        byte[] unheld = new byte[32];
        new java.security.SecureRandom().nextBytes(unheld);
        authority(spec.code()).ensureClient(performing.name(),
                java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(unheld),
                List.of(cloud.jengu.dbo.auth.Scopes.WORK),
                performing.sealing(), performing.signing());
        LOG.info("processor enrolled: tenant={} processor={}", spec.code(), performing.name());
    }

    /**
     * Whether the register changed since this tenant last authorised one.
     *
     * <p>ONE COMPARISON, which is what the register being a single value is
     * for: a tenant does not audit rows, it asks whether what it agreed to is
     * still what is happening. Empty means it has never read one, which is a
     * different answer from *changed* and has to stay one.
     */
    public java.util.Optional<Boolean> fleetRegisterChanged(String tenant) {
        TenantRuntime serving = runtimes.get(tenant);
        if (serving == null || (serving.spec().authorised().isEmpty()
                && serving.spec().terms().isEmpty()
                && authorisationsOf(serving).given().isEmpty())) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(!unapprovedRows(tenant).isEmpty());
    }

    /**
     * The rows this tenant authorised, by digest: what it said at its own
     * door, once it has, and otherwise what its declaration says.
     *
     * <p><b>The tenant's own record replaces the declaration's list</b>, not
     * adds to it. The declaration is the provider's to write, and a row the
     * tenant withdrew at its door must not stand because the provider's file
     * still names it. Read on every ask, so a withdrawal reaches the next
     * request on every node.
     */
    Set<String> authorisedBy(String tenant, TenantRuntime serving) {
        // What the terms agree to stands beside either, whatever the door says.
        Set<String> standing = new java.util.LinkedHashSet<>(
                agreedInTerms(tenant, serving).keySet());
        Optional<RegisterAuthorisations.Standing> door = authorisationsOf(serving).given();
        if (door.isEmpty()) {
            standing.addAll(serving.spec().authorised());
            return standing;
        }
        Map<String, FleetRegister.Agreement> purposes = new java.util.HashMap<>();
        door.get().purposes().forEach((code, agreed) -> purposes.put(code, agreed.agreement()));
        standing.addAll(FleetRegister.standing(fleetRegister(tenant), door.get().rows().keySet(),
                purposes));
        return standing;
    }

    /** The rows standing by the terms the tenant signed, by digest, naming the terms. */
    private Map<String, String> agreedInTerms(String tenant, TenantRuntime serving) {
        Map<String, String> agreed = new java.util.LinkedHashMap<>();
        if (serving.spec().terms().isEmpty()) {
            return agreed;
        }
        List<FleetRegister.Row> rows = fleetRegister(tenant);
        for (TenantSpec.Terms terms : serving.spec().terms()) {
            FleetRegister.standing(rows, terms.rows(), terms.purposes())
                    .forEach(digest -> agreed.putIfAbsent(digest, terms.name()));
        }
        return agreed;
    }

    /** What the tenant authorised at its door, or empty where it never has. */
    Optional<RegisterAuthorisations.Standing> authorisedAtTheDoor(String tenant) {
        TenantRuntime serving = runtimes.get(tenant);
        return serving == null ? Optional.empty() : authorisationsOf(serving).given();
    }

    /**
     * The tenant authorises exactly these rows and purposes of its register,
     * withdrawing every other, as {@code by}. A purpose is agreed to the
     * participants and types of the rows serving it now.
     *
     * @throws IllegalStateException at a place, whose origin is where a
     *         tenant authorises
     * @throws IllegalArgumentException naming a digest the register does not
     *         carry, or a purpose no row of it serves, since a tenant agrees
     *         to what it read
     */
    RegisterAuthorisations.Standing authoriseRegister(String tenant, List<String> digests,
            List<String> purposes, String by) {
        TenantRuntime serving = runtimes.get(tenant);
        if (serving == null) {
            throw new IllegalArgumentException("no tenant '" + tenant + "' is served here");
        }
        if (places.contains(tenant)) {
            throw new IllegalStateException(tenant + " is served here as a place of it, and "
                    + "it authorises its register at its origin: ask there");
        }
        List<FleetRegister.Row> register = fleetRegister(tenant);
        Set<String> read = register.stream().map(FleetRegister.Row::digest)
                .collect(java.util.stream.Collectors.toSet());
        List<String> unread = digests.stream().filter(digest -> !read.contains(digest))
                .toList();
        if (!unread.isEmpty()) {
            throw new IllegalArgumentException("the register does not carry " + unread
                    + ": a tenant authorises the rows it read, so read the register again");
        }
        for (FleetRegister.Row row : register) {
            if (row.goesNowhereKnown() && (digests.contains(row.digest())
                    || (row.purpose() != null && purposes.contains(row.purpose().code())))) {
                throw new IllegalArgumentException("'" + row.step() + "' sends to '"
                        + row.recipient().role() + "', which neither this tenant's zone nor "
                        + "its declaration names an organisation for, and nobody can agree "
                        + "to give data to an organisation the register cannot name");
            }
        }
        Map<String, FleetRegister.Agreement> agreed = new java.util.LinkedHashMap<>();
        for (String purpose : purposes) {
            List<FleetRegister.Row> rows = FleetRegister.serving(register, purpose);
            if (rows.isEmpty()) {
                throw new IllegalArgumentException("no row of the register serves '" + purpose
                        + "': a tenant authorises the purposes it read, so read the register "
                        + "again");
            }
            agreed.put(purpose, FleetRegister.Agreement.over(rows));
        }
        RegisterAuthorisations.Standing now = authorisationsOf(serving).authorise(digests,
                agreed, by, java.time.Instant.now());
        tellWhatStands(tenant);
        return now;
    }

    /**
     * What stands of this tenant's register here, for an application beside
     * the store: read on the spot, and telling its listeners when it changes.
     * The same one across the tenant's rebuilds.
     */
    public cloud.jengu.dbo.tenant.api.RegisterStanding registerStanding(String tenant) {
        return standings.computeIfAbsent(tenant,
                code -> new StandingWatch(code, () -> standingOf(code)));
    }

    /**
     * What a place of this tenant holds here, for an application on the place:
     * read on the spot, as the node's row reads it. Empty where this node
     * serves no place of the tenant.
     */
    public java.util.Optional<cloud.jengu.dbo.tenant.api.PlaceHoldings> placeHoldings(
            String tenant) {
        if (!places.contains(tenant)) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(() -> {
            TenantRuntime serving = runtimes.get(tenant);
            javax.sql.DataSource placeDb = tenantDataSources.get(tenant);
            if (serving == null || placeDb == null) {
                throw new IllegalStateException("tenant " + tenant + " is not serving here");
            }
            return holdingsOf(tenant, serving, placeDb);
        });
    }

    private cloud.jengu.dbo.tenant.api.PlaceHoldings.Holdings holdingsOf(String code,
            TenantRuntime serving, javax.sql.DataSource placeDb) {
        // What retention waits on is what the declaration bounds; the
        // store's own housekeeping is said apart.
        Map<String, java.time.Duration> heldElsewhere = new java.util.HashMap<>();
        serving.spec().policies().retention().forEach((type, rule) -> {
            java.time.Duration shortest = rule.removeAfterHeldElsewhere();
            for (cloud.jengu.dbo.policy.TenantPolicies.Retention profile
                    : rule.profiles().values()) {
                if (profile.removeAfterHeldElsewhere() != null && (shortest == null
                        || profile.removeAfterHeldElsewhere().compareTo(shortest) < 0)) {
                    shortest = profile.removeAfterHeldElsewhere();
                }
            }
            if (shortest != null) {
                heldElsewhere.put(type, shortest);
            }
        });
        cloud.jengu.dbo.postgres.HeldAtAPlace held = cloud.jengu.dbo.postgres.HeldAtAPlace.in(
                placeDb, versions.require(serving.spec().face()).domain(),
                serving.spec().policies().bounded(),
                java.util.List.of(cloud.jengu.dbo.work.WorkModel.DOMAIN), heldElsewhere);
        Map<String, cloud.jengu.dbo.tenant.api.PlaceHoldings.Part> alone =
                new java.util.TreeMap<>();
        held.alone().forEach((type, part) -> alone.put(type, part(part)));
        Map<String, cloud.jengu.dbo.tenant.api.PlaceHoldings.Part> elsewhere =
                new java.util.TreeMap<>();
        held.elsewhere().forEach((type, part) -> elsewhere.put(type, part(part)));
        // A node whose reconciler is not running sweeps only when asked.
        java.time.Instant next = reconciler == null ? null
                : lastSweepMillis == 0 ? java.time.Instant.now()
                : java.time.Instant.ofEpochMilli(lastSweepMillis).plus(RETENTION_EVERY);
        return new cloud.jengu.dbo.tenant.api.PlaceHoldings.Holdings(part(held.aloneInTotal()),
                alone, part(held.elsewhereInTotal()), elsewhere, held.unbounded(),
                lastSwept.get(code), next, part(held.declinedInTotal()));
    }

    private static cloud.jengu.dbo.tenant.api.PlaceHoldings.Part part(
            cloud.jengu.dbo.postgres.HeldAtAPlace.Part part) {
        return new cloud.jengu.dbo.tenant.api.PlaceHoldings.Part(part.versions(), part.bytes(),
                part.oldest(), part.goesFrom());
    }

    /** A part of what a place holds, in total and by type, as the node's row says it. */
    private static Map<String, Object> said(cloud.jengu.dbo.tenant.api.PlaceHoldings.Part total,
            Map<String, cloud.jengu.dbo.tenant.api.PlaceHoldings.Part> byType) {
        Map<String, Object> said = saidOf(total);
        Map<String, Object> types = new java.util.TreeMap<>();
        byType.forEach((type, part) -> types.put(type, saidOf(part)));
        said.put("byType", types);
        return said;
    }

    private static Map<String, Object> saidOf(cloud.jengu.dbo.tenant.api.PlaceHoldings.Part part) {
        Map<String, Object> said = new java.util.LinkedHashMap<>();
        said.put("versions", part.versions());
        said.put("bytes", part.bytes());
        said.put("oldest", part.oldest() == null ? "" : part.oldest().toString());
        said.put("goesFrom", part.goesFrom() == null ? "" : part.goesFrom().toString());
        return said;
    }

    private cloud.jengu.dbo.tenant.api.RegisterStanding.Standing standingOf(String code) {
        RegisterHandler.Reading reading = registerOf(code);
        List<FleetRegister.Row> rows = reading.register();
        Map<String, cloud.jengu.dbo.tenant.api.RegisterStanding.State> purposes =
                new java.util.LinkedHashMap<>();
        for (Map<String, Object> purpose : RegisterHandler.purposes(rows,
                reading.agreedPurposes(), reading.purposesInTerms())) {
            purposes.put(String.valueOf(purpose.get("code")),
                    cloud.jengu.dbo.tenant.api.RegisterStanding.State.valueOf(
                            String.valueOf(purpose.get("state"))
                                    .toUpperCase(java.util.Locale.ROOT)));
        }
        // A row going to nobody named is never unapproved and never stands.
        Set<String> notStanding = new java.util.HashSet<>();
        unapprovedRows(code).forEach(row -> notStanding.add(row.step()));
        rows.stream().filter(FleetRegister.Row::goesNowhereKnown)
                .forEach(row -> notStanding.add(row.step()));
        Set<String> steps = new java.util.TreeSet<>();
        rows.stream().map(FleetRegister.Row::step).filter(step -> !notStanding.contains(step))
                .forEach(steps::add);
        TenantRuntime serving = runtimes.get(code);
        return new cloud.jengu.dbo.tenant.api.RegisterStanding.Standing(purposes, steps,
                serving == null ? null : authorisationsOf(serving).authorisedAt().orElse(null),
                places.contains(code) ? readToTheEnd.get(authorisationStreamOf(code)) : null);
    }

    /** Tells every serving tenant's listeners what stands, where it changed. */
    private void tellWhatStands() {
        standings.keySet().forEach(this::tellWhatStands);
    }

    private void tellWhatStands(String tenant) {
        StandingWatch watch = standings.get(tenant);
        if (watch == null || !runtimes.containsKey(tenant)) {
            return;
        }
        try {
            watch.tell();
        } catch (RuntimeException unread) {
            // The register could not be read this round; the next one tells.
            LOG.warn("what stands of tenant {}'s register could not be read: {}", tenant,
                    unread.toString());
        }
    }

    private static RegisterAuthorisations authorisationsOf(TenantRuntime serving) {
        // The runtime's engine is the policy store every write and trail
        // entry of the tenant goes through.
        return new RegisterAuthorisations(
                (cloud.jengu.dbo.policy.PolicyObjectStore) serving.engine());
    }

    /**
     * Which rows this tenant has not authorised — the new ones and the widened.
     *
     * <p>Per row rather than per register, because what a deployment may do
     * about an unapproved row depends on the row: halting for a brand-new one
     * while the rest of the register carries on is the behaviour decision six
     * asks for, and a single value over the whole register could not express
     * it.
     */
    public List<FleetRegister.Row> unapprovedRows(String tenant) {
        TenantRuntime serving = runtimes.get(tenant);
        return serving == null ? List.of()
                : FleetRegister.unapproved(fleetRegister(tenant), authorisedBy(tenant, serving));
    }

    /**
     * Which steps this tenant's work must not reach, because a row it opens is
     * unapproved and that row says not until it is.
     *
     * <p><b>Refusal is available here and nowhere else in this design</b>, and
     * the reason is the order of events: approval is known BEFORE anything is
     * sealed, so declining to offer the work actually prevents the processing.
     * Everywhere downstream the processor already holds the key and only
     * detection is possible.
     *
     * <p>It refuses by not offering rather than by refusing to seal later. The
     * effect is the same and the failure is cleaner: work never claimed cannot
     * be work held by a performer that is then told it may not look.
     */
    /**
     * Every row this tenant's work is going through without authorisation.
     *
     * <p>The other half of the posture, and the half that carries the cost of
     * the default running: an incident that stands until the row is authorised,
     * names what is being opened, and says how long.
     */
    public List<UnapprovedProcessing.Incident> unapprovedProcessing(String tenant) {
        TenantRuntime serving = runtimes.get(tenant);
        return serving == null ? List.of()
                : UnapprovedProcessing.of(tenant, unapprovedRows(tenant), serving.engine());
    }

    /**
     * What this tenant's work is not offered to, answered each pass.
     *
     * <p>Two different facts and one instruction. A tenant DECLINED a step, or
     * it has not yet authorised a row the deployment says may not run until it
     * does — and the register is where the difference is readable. From the
     * joiner's side both mean: leave this tenant's work where it is.
     */
    private Set<String> notOfferedTo(String tenant) {
        Set<String> notOffered = new java.util.LinkedHashSet<>(declinedBy(tenant));
        notOffered.addAll(withheldFrom(tenant));
        return notOffered;
    }

    Set<String> withheldFrom(String tenant) {
        Set<String> withheld = new java.util.LinkedHashSet<>();
        for (FleetRegister.Row row : unapprovedRows(tenant)) {
            if (row.posture() == TenantSpec.FleetStep.Posture.NOT_UNTIL_APPROVED) {
                withheld.add(row.step());
            }
        }
        return withheld;
    }

    /**
     * The register this tenant reads: every payload the deployment opens of
     * its data.
     *
     * <p>Derived on the spot from the declaration and from what this tenant
     * declined, because that is the only way the register and the thing it
     * describes cannot drift apart.
     */
    public List<FleetRegister.Row> fleetRegister(String tenant) {
        ZoneTree tree = zones;
        List<FleetRegister.Row> rows = new java.util.ArrayList<>(
                FleetRegister.of(declaredFleetSteps, declinedBy(tenant),
                        role -> tree.recipient(tenant, role)));
        TenantRuntime serving = runtimes.get(tenant);
        // Rows a place would never act on, since its origin hands the work
        // over: a register listing them would be one nobody can act on.
        if (serving != null && !places.contains(tenant)) {
            rows.addAll(FleetRegister.handed(serving.spec().steps()));
        }
        // The purposes its own steps open its data for, a place's as its origin's:
        // the work a place performs waits for the tenant's word as the origin's does.
        if (serving != null) {
            rows.addAll(FleetRegister.own(serving.spec().steps()));
        }
        rows.addAll(FleetRegister.ofZones(zones.chainOf(tenant), zones::permitted));
        return List.copyOf(rows);
    }

    /**
     * Where this tenant's trail disagrees with the register it was shown.
     *
     * <p>An incident rather than a refusal, because an enrolled processor holds
     * the key and no cryptography stops a party that can decrypt from
     * decrypting. Read from the tenant's own records, so the account a tenant
     * acts on and the evidence behind it are one thing.
     */
    public List<RegisterVersusTrail.Incident> fleetDisagreements(String tenant) {
        TenantRuntime serving = runtimes.get(tenant);
        if (serving == null) {
            return List.of();
        }
        return RegisterVersusTrail.of(fleetRegister(tenant), fleetStepCodes,
                serving.engine());
    }

    /** What the register door reads for one tenant, each time it is asked. */
    private RegisterHandler.Reading registerOf(String code) {
        return new RegisterHandler.Reading() {
            @Override
            public List<FleetRegister.Row> register() {
                return fleetRegister(code);
            }

            @Override
            public Set<String> declined() {
                return declinedBy(code);
            }

            @Override
            public Optional<Boolean> changed() {
                return fleetRegisterChanged(code);
            }

            @Override
            public List<FleetRegister.Row> unapproved() {
                return unapprovedRows(code);
            }

            @Override
            public List<UnapprovedProcessing.Incident> unapprovedProcessing() {
                return TenantRuntimeManager.this.unapprovedProcessing(code);
            }

            @Override
            public List<RegisterVersusTrail.Incident> disagreements() {
                return fleetDisagreements(code);
            }

            @Override
            public Optional<Map<String, RegisterHandler.Authorised>> authorised() {
                return authorisedAtTheDoor(code).map(given -> {
                    Map<String, RegisterHandler.Authorised> said = new java.util.LinkedHashMap<>();
                    given.rows().forEach((digest, row) -> said.put(digest,
                            new RegisterHandler.Authorised(row.by(), row.at())));
                    return said;
                });
            }

            @Override
            public Map<String, String> agreedInTerms() {
                TenantRuntime serving = runtimes.get(code);
                return serving == null ? Map.of()
                        : TenantRuntimeManager.this.agreedInTerms(code, serving);
            }

            @Override
            public Map<String, RegisterHandler.AgreedPurpose> purposesInTerms() {
                TenantRuntime serving = runtimes.get(code);
                Map<String, RegisterHandler.AgreedPurpose> said = new java.util.LinkedHashMap<>();
                if (serving != null) {
                    for (TenantSpec.Terms terms : serving.spec().terms()) {
                        terms.purposes().forEach((purpose, agreement) -> said.putIfAbsent(
                                purpose, new RegisterHandler.AgreedPurpose(terms.name(), null,
                                        agreement)));
                    }
                }
                return said;
            }

            @Override
            public Optional<RegisterHandler.Held> held() {
                TenantRuntime serving = runtimes.get(code);
                if (serving == null || !places.contains(code)) {
                    return Optional.empty();
                }
                return Optional.of(new RegisterHandler.Held(
                        authorisationsOf(serving).authorisedAt().orElse(null),
                        readToTheEnd.get(authorisationStreamOf(code))));
            }

            @Override
            public Map<String, RegisterHandler.AgreedPurpose> agreedPurposes() {
                Map<String, RegisterHandler.AgreedPurpose> said = new java.util.LinkedHashMap<>();
                authorisedAtTheDoor(code).ifPresent(given -> given.purposes().forEach(
                        (purpose, agreed) -> said.put(purpose, new RegisterHandler.AgreedPurpose(
                                agreed.by(), agreed.at(), agreed.agreement()))));
                return said;
            }
        };
    }

    /** What this tenant wrote down that it will not have done to its data. */
    private Set<String> declinedBy(String code) {
        TenantRuntime serving = runtimes.get(code);
        return serving == null ? Set.of() : serving.spec().declines();
    }

    /**
     * A bean of this deployment performs the step it names, for every tenant.
     *
     * <p>The other half of the whiteboard the joiner feeds. A deployment
     * declares a step and provisions its substrate; an application registers a
     * bean saying which step it performs; and this is where the two meet. The
     * application constructs nothing — no consumer, no durable layer, no pool
     * — for the same reason a tenant-level worker constructs no runner: the
     * wiring is the container's, and an application writing it is an
     * application that has to be changed when the wiring is.
     *
     * <p>Refused for a step this deployment never declared, because a bean
     * accepted for one would sit correct and be called by nothing — the queue
     * it would be fed from does not exist.
     *
     * @param bean     what performs the work, naming its own step
     * @param identity who the runs it closes are recorded as
     * @return how to stop performing it
     */
    public AutoCloseable performing(cloud.jengu.dbo.runner.StepService bean,
            cloud.jengu.dbo.work.Executor identity) {
        String code = bean.step();
        if (bean.declaration().isPresent()) {
            // INTRODUCING IS THE OTHER LEVEL'S. A tenant-level service may
            // bring a step nobody declared and have it taken up; a fleet step
            // is the DEPLOYMENT's, declared in the deployment's own record
            // before any bean said anything. Accepting a declaration here
            // would make it look as though a bean could add to what the
            // deployment performs, which is the one thing the level split
            // exists to stop.
            throw new IllegalArgumentException("'" + code + "' is performed for the fleet and "
                    + "carries its own declaration. A fleet step is declared by the deployment, "
                    + "so there is nothing to introduce: take the declaration off, or declare "
                    + "the step in the deployment's own record");
        }
        // HELD, THEN TAKEN UP. A bundle registering a bean and a deployment
        // declaring its steps are two arrivals in no fixed order: the
        // application's bundle may resolve before the declaration is read, and
        // under a Spring assembly it ordinarily does. Refusing here would make
        // whether an application works depend on bundle start order, which is
        // the shape of defect that passes every test and fails on somebody
        // else's machine.
        offered.put(code, new Offered(bean, identity));
        takeUp(code);
        return () -> {
            offered.remove(code);
            cloud.jengu.dbo.stream.StepConsumer serving = consumerFor(code);
            if (serving != null) {
                serving.stopPerforming(code);
            }
        };
    }

    /** A bean this deployment holds, and who its runs are recorded as. */
    private record Offered(cloud.jengu.dbo.runner.StepService bean,
            cloud.jengu.dbo.work.Executor identity) {
    }

    /**
     * Gives the bean for one step to the consumer that serves its substrate,
     * building that consumer if this is the first bean on it.
     *
     * <p>Returns quietly where the step is not declared here, because that is
     * the ordinary state of a bean that arrived before the declaration did.
     * A bean naming a step this deployment never declares stays held and is
     * never called, and {@link #fleetDisagreements()} is where that shows.
     */
    private synchronized void takeUp(String code) {
        Offered holding = offered.get(code);
        javax.sql.DataSource substrate = stepSubstrates.get(code);
        TenantSpec.FleetStep declared = declaredFleetSteps.stream()
                .filter(step -> step.code().equals(code))
                .findFirst()
                .orElse(null);
        if (holding == null || substrate == null || declared == null) {
            return;
        }
        cloud.jengu.dbo.work.Executor identity = holding.identity();
        cloud.jengu.dbo.runner.StepService bean = holding.bean();
        // EVERY STEP ON THAT SUBSTRATE, not just this one. The consumer's
        // queues are fixed when it launches, so a consumer built for one step
        // could never take up a bean for the step beside it — and both steps
        // named one substrate precisely to share this.
        Set<String> together = declaredFleetSteps.stream()
                .filter(step -> step.substrateName().equals(declared.substrateName()))
                .map(TenantSpec.FleetStep::code)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        cloud.jengu.dbo.stream.StepConsumer consumer = consumers.computeIfAbsent(
                declared.substrateName(),
                name -> new cloud.jengu.dbo.stream.StepConsumer(substrate, together,
                        claimsAs(identity)));
        consumer.performing(bean);
        LOG.info("fleet step performed here: step={} substrate={} by={}",
                code, declared.substrateName(), bean.getClass().getName());
    }

    /**
     * What the deployment offers one tenant of one step, for its own door.
     *
     * <p>Every refusal here is a thing the tenant said, which is why they are
     * separate answers rather than one absence. A step this deployment never
     * declared is not found; a step the tenant declined, or one whose register
     * row it has not authorised while the step's posture says to wait, is
     * found and refused with what the tenant would have to change. Collapsing
     * the three into a 404 would leave a tenant unable to tell "the
     * deployment does not do this" from "you told us not to".
     */
    /** What this deployment offers at a tenant's door beyond the tenant's own steps. */
    private final StepSurface.Fleet offeredAtDoors = new StepSurface.Fleet() {
        @Override
        public StepSurface.Fleet.Offer offer(String tenant, String stepCode) {
            return offerOf(tenant, stepCode);
        }

        @Override
        public StepSurface.Fleet.Offer exchange(String tenant, String stepCode, String to) {
            return exchangeOf(tenant, stepCode, to);
        }

        @Override
        public String handedTo(String tenant, String stepCode) {
            return handedToOf(tenant, stepCode);
        }

        @Override
        public boolean aPlace(String tenant) {
            return places.contains(tenant);
        }

        @Override
        public boolean servesAPlace(String tenant, String place) {
            return java.util.Optional.ofNullable(runtimes.get(tenant))
                    .map(serving -> serving.replication().aPlace(place)).orElse(false);
        }

        @Override
        public java.util.Optional<String> placeThatMade(String tenant, String reference) {
            return java.util.Optional.ofNullable(runtimes.get(tenant))
                    .flatMap(serving -> serving.replication().placeThatMade(reference));
        }

        @Override
        public boolean holdersStart(String tenant, String handedStep, String part) {
            if (handedToOf(tenant, handedStep) == null) {
                return false;
            }
            // The one row, by the work it is part of: the same step named
            // under other handed work is authorised as itself.
            java.util.function.Predicate<FleetRegister.Row> thePart = row ->
                    row.authority() == FleetRegister.Authority.TENANT
                            && handedStep.equals(row.partOf()) && part.equals(row.step());
            return fleetRegister(tenant).stream().anyMatch(thePart)
                    && unapprovedRows(tenant).stream().noneMatch(thePart);
        }
    };

    /**
     * The provider a tenant's work of its own step may be handed to: asked
     * each time, so a withdrawn row stops the next hand-over.
     */
    private String handedToOf(String tenant, String stepCode) {
        String provider = managementCode;
        // A place's deployment may have a provider of its own, and it is not
        // the one the tenant hands work to.
        if (provider == null || provider.equals(tenant) || places.contains(tenant)
                || withheldFrom(tenant).contains(stepCode)) {
            return null;
        }
        boolean stands = fleetRegister(tenant).stream().anyMatch(row ->
                row.authority() == FleetRegister.Authority.TENANT && row.partOf() == null
                        && row.step().equals(stepCode));
        return stands ? provider : null;
    }

    /**
     * An exchange a jurisdiction above this tenant declares, asked for to go
     * to the tenant named.
     *
     * <p>Refused, with the tree's own words, where there is no way to go: the
     * two tenants share no zone, or a zone on the way does not permit the
     * process. Nothing is authored for a crossing that could not be carried.
     */
    private StepSurface.Fleet.Offer exchangeOf(String tenant, String stepCode, String to) {
        ZoneTree tree = zones;
        Optional<TenantSpec.Step> step = tree.exchangeStep(tenant, stepCode);
        if (step.isEmpty()) {
            return null;
        }
        if (to == null) {
            return new StepSurface.Fleet.Offer(step.get().slots(), null, step.get().awaits());
        }
        try {
            ZoneTree.Route route = tree.route(tenant, to);
            String process = ZoneTree.processOf(stepCode);
            if (!route.permits(process)) {
                List<String> refusing = new java.util.ArrayList<>();
                if (!tree.permitted(route.lowest()).contains(process)) {
                    refusing.add(route.lowest());
                }
                route.zones().stream().filter(zone -> !tree.permitted(zone).contains(process))
                        .forEach(refusing::add);
                return new StepSurface.Fleet.Offer(step.get().slots(), "'" + process
                        + "' is not permitted by " + refusing + " on the way from " + tenant
                        + " to " + to + " through " + route.zones(), step.get().awaits());
            }
        } catch (IllegalArgumentException noWay) {
            return new StepSurface.Fleet.Offer(step.get().slots(), noWay.getMessage(),
                    step.get().awaits());
        }
        return new StepSurface.Fleet.Offer(step.get().slots(), null, step.get().awaits());
    }

    private StepSurface.Fleet.Offer offerOf(String tenant, String stepCode) {
        TenantSpec.FleetStep declared = declaredFleetSteps.stream()
                .filter(step -> step.code().equals(stepCode))
                .findFirst()
                .orElse(null);
        if (declared == null) {
            return null;
        }
        if (declinedBy(tenant).contains(stepCode)) {
            return new StepSurface.Fleet.Offer(declared.slots(), "this tenant declines '"
                    + stepCode + "', so the deployment performs none of its work: remove it "
                    + "from 'declines' in this tenant's declaration to ask for it");
        }
        if (withheldFrom(tenant).contains(stepCode)) {
            List<String> purposes = unapprovedRows(tenant).stream()
                    .filter(row -> row.step().equals(stepCode) && row.purpose() != null)
                    .map(row -> "'" + row.purpose().code() + "'").distinct().toList();
            return new StepSurface.Fleet.Offer(declared.slots(), "'" + stepCode + "' opens "
                    + "data of this tenant" + (purposes.isEmpty() ? ""
                            : " for " + String.join(" and ", purposes))
                    + " under a register row it has not authorised, and the step is declared "
                    + "not to process until it is: authorise the row"
                    + (purposes.isEmpty() ? "" : ", or what it is for,")
                    + " at this tenant's register door to ask for it");
        }
        return new StepSurface.Fleet.Offer(declared.slots(), null);
    }

    /**
     * Steps a bean here performs that this deployment does not declare.
     *
     * <p>Empty in a deployment whose declaration and whose application agree,
     * which is the only reason it can be read as an answer. A code in here is
     * either a bean that arrived first — true for a moment at every startup —
     * or a bean that will never be called, and the two look the same until
     * the declaration has been read. What makes it worth asking is that the
     * second case is otherwise perfectly quiet.
     */
    public Set<String> awaitingDeclaration() {
        return offered.keySet().stream()
                .filter(code -> !stepSubstrates.containsKey(code))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** The consumer serving that step's substrate, or null while none is built. */
    private cloud.jengu.dbo.stream.StepConsumer consumerFor(String code) {
        return declaredFleetSteps.stream()
                .filter(step -> step.code().equals(code))
                .findFirst()
                .map(step -> consumers.get(step.substrateName()))
                .orElse(null);
    }

    /**
     * How a performer holds the run it was handed: on the tenant's own lane.
     *
     * <p>Built per registration so the executor on the run is the one that
     * registered, and not a name this manager invented.
     */
    private cloud.jengu.dbo.stream.FleetPerformer.Claims claimsAs(
            cloud.jengu.dbo.work.Executor identity) {
        return new cloud.jengu.dbo.stream.LaneClaims(
                (tenant, step) -> fleetLane(tenant, step, identity),
                (tenant, runKey) -> runtime(tenant)
                        .map(runtime -> new cloud.jengu.dbo.work.Runs(runtime.engine()))
                        .flatMap(runs -> runs.byKey(runKey)));
    }

    /** The joiner, for a test that needs one deterministic pass. */
    public java.util.Optional<cloud.jengu.dbo.stream.StepJoiner> stepJoiner() {
        return java.util.Optional.ofNullable(joiner);
    }

    /**
     * Where each declared fleet step's work is to be queued.
     *
     * <p>Two steps naming one substrate answer with the SAME DataSource,
     * which is the property placement exists for: a deployment running
     * everything in one application points them at one name and pays for one.
     */
    public Map<String, javax.sql.DataSource> stepSubstrates() {
        return Map.copyOf(stepSubstrates);
    }

    /** One deterministic reconciliation round. Returns codes currently served. */
    /**
     * What a declared tenant that is not serving would say if asked:
     * the trouble ledger, code (or {@code spec:<file>} for a spec that never
     * parsed) to reason. A bring-up failure is caught into this ledger and
     * the tenant simply never serves — so a caller that only probes the
     * endpoint meets a bare 404 three steps from the cause. This is the
     * accessor that closes that distance: harnesses assert against it, and
     * an operator surface can render it.
     */
    public Map<String, String> troubles() {
        Map<String, String> reasons = new java.util.LinkedHashMap<>();
        trouble.forEach((code, why) -> reasons.put(code, why.reason()));
        return reasons;
    }

    /**
     * What of each place's work stays at it rather than going to its tenant,
     * place code to why, as its last round found: a place handing its trail
     * and none of its work is otherwise indistinguishable from one with no
     * work to hand.
     */
    public Map<String, String> workKeptAtPlaces() {
        return Map.copyOf(keptAtPlaces);
    }

    /** The tenant's own authority, for tools and tests that mint its clients. */
    public cloud.jengu.dbo.auth.TenantAuthority authority(String code) {
        return authorities.get(code);
    }

    /**
     * The tenant's policies, with its partner declared as an audience when
     * the tenant did not declare one itself: runs and the trail, revealed in
     * the omitting mode — the journey, never a document, purposes only if
     * the tenant says so. The relation says which tenants a partner may read
     * at all; this says what of each.
     */
    static cloud.jengu.dbo.policy.TenantPolicies policiesOf(TenantSpec spec) {
        // What a partner sees, unless the tenant says otherwise: the journey
        // of its runs, never their documents. Who is a partner here is the
        // authority's to decide, per token.
        return spec.policies().withAudienceUnlessDeclared(
                cloud.jengu.dbo.auth.TenantAuthority.PARTNER_AUDIENCE,
                new cloud.jengu.dbo.policy.TenantPolicies.Audience(
                        Set.of(cloud.jengu.dbo.work.WorkModel.TYPE, "AuditEntry"),
                        cloud.jengu.dbo.core.api.Disclosure.Mode.OMIT));
    }

    /** The types a lane may carry by type: the tenant's declared types minus the person-typed ones. */
    static Set<String> declarationTypes(TenantSpec spec) {
        Set<String> people = spec.pdi()
                ? cloud.jengu.dbo.pdi.PdiSpec.fhir().personTypes().keySet() : Set.of();
        Set<String> admitted = new java.util.TreeSet<>();
        for (cloud.jengu.dbo.fhir.common.FhirTypeConfig type : spec.types()) {
            if (!people.contains(type.typeName())) {
                admitted.add(type.typeName());
            }
        }
        return admitted;
    }

    /** A partner's issuer, derived from this tenant's own: the same authority base, the partner's code. */
    private static String partnerIssuer(String ownIssuer, String code, String partner) {
        return ownIssuer.replace("/t/" + code + "/", "/t/" + partner + "/");
    }

    /**
     * One pass, and every bring-up it began, finished: what the asker sees
     * returned is what the deployment serves once the declarations it just
     * read have been acted on. The beat the deployment runs on its own does
     * not wait like this — see {@link #pass()} — but a caller asking for a
     * pass is asking what came of it.
     */
    public Set<String> scanOnce() {
        pass();
        // Outside the monitor: a bring-up takes none, and the beat goes on
        // meanwhile, so a tenant withdrawn while this waits is still taken
        // down on time.
        awaitBringUps();
        synchronized (this) {
            settle();
        }
        // A declaration read this beat may leave a row standing no more.
        tellWhatStands();
        return codes();
    }

    /**
     * One beat of the deployment, which begins what each declaration asks for
     * and returns without waiting for it.
     *
     * <p><b>Not waiting is the point.</b> A pass that waited for its bring-ups
     * was as long as the slowest of them, and everything else a pass does
     * waited too: a tenant withdrawn while another was coming up stayed
     * served until that one finished, a serving tenant declared differently
     * kept what it was, and the next pass could not start to notice either.
     * A bring-up is minutes of somebody else's storage when it is slow, so a
     * retraction took minutes for a reason that had nothing to do with the
     * tenant retracted. Now each tenant's work is its own: begun here, at
     * most one at a time per tenant, and the pass moves on.
     */
    private synchronized void pass() {
        // A tenant whose owner took its key away stops before anything else is
        // asked of it.
        sealWhatNoLongerUnwraps();
        // The declarations first, then what this deployment does about them.
        // Applying is what turns a source into the records the sweep below
        // reads; a deployment with no managing tenant has no records and reads
        // its source directly, which is the floor every deployment starts on
        // and the one the managing tenant itself comes up over.
        try {
            lastApplication = recordDeclarations();
        } catch (RuntimeException unreadable) {
            // Said already, in the ledger and the log. The tenants already
            // declared are unaffected, and the records stand as they were.
            lastApplication = cloud.jengu.dbo.sync.ConfigApplication.Outcome.NOTHING;
        }
        Set<String> declared = java.util.concurrent.ConcurrentHashMap.newKeySet();
        // Together, not one after another. Bring-up is minutes of somebody
        // else's waiting — a database, a schema, a secret that has not landed
        // — and doing them in turn made a queue whose length was the
        // deployment's size: a consumer declaring two dozen tenants at once
        // got the first few and a refusal for everyone behind them, which
        // reads as a broken tenant rather than a busy one.
        // What is declared, plus what it implies: a zone reaching a face it
        // was not written in is converted once, by a tenant that exists to do
        // it, rather than by each of its tenants separately.
        java.util.List<cloud.jengu.dbo.sync.ConfigApplication.Declared> declarations =
                new java.util.ArrayList<>(declaredNow());
        declarations.addAll(ZoneProjections.neededBy(declarations));
        // THE JURISDICTIONS, read from every declaration at once. A zone is a
        // relation between files — what one names, another must be — so it is
        // judged over all of them here, before any is begun, rather than by
        // each bring-up against whatever happens to be serving.
        List<TenantSpec> parsed = parsedOf(declarations);
        ZoneTree tree = ZoneTree.of(parsed);
        zones = tree;
        partners = parsed.stream()
                .filter(spec -> spec.partnerOf() != null
                        && spec.partnerOf().equals(managementCode))
                .map(TenantSpec::code)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        // What is declared is known before anything is begun, because the
        // retraction below reads it and the work no longer finishes first.
        // The same codes the work itself would add: a parsed spec's, or the
        // code a refused one still names.
        for (cloud.jengu.dbo.sync.ConfigApplication.Declared declaration : declarations) {
            codeOf(declaration).ifPresent(declared::add);
        }
        for (cloud.jengu.dbo.sync.ConfigApplication.Declared declaration : declarations) {
          begin(codeOf(declaration).orElse("spec:" + declaration.name()), () -> {
            String named = declaration.name();
            try {
                TenantSpec spec = TenantSpec.parse(new String(declaration.payload(),
                        java.nio.charset.StandardCharsets.UTF_8));
                declaredAs.put(spec.code(), new String(declaration.payload(),
                        java.nio.charset.StandardCharsets.UTF_8));
                // DECLARED FIRST, REFUSED SECOND, and the order is the whole
                // of whether a refusal can be read. A file that declares a
                // tenant declares it whether or not the store will serve it,
                // and this pass drops the trouble ledger's entry for any code
                // nothing declares — so a refusal raised before this line is
                // swept away in the same pass that raised it, leaving a tenant
                // that does not serve and no reason anywhere. It also decides
                // what happens to a tenant ALREADY serving when the deployment
                // grows a colliding code: declared, so it is not retracted,
                // and refused, so the contradiction is on the ledger against
                // it. What is wrong is the pair of declarations, and taking
                // the tenant down would punish whichever side did not change.
                declared.add(spec.code());
                // This sweep is the ordinary tenants' road. The management
                // tenant arrives through configuration and never through
                // here, which is the same reason the retraction loop below
                // skips it — so a fleet step reaching this line is one
                // declared by somebody who may not.
                TenantSpec.onlyTheDeploymentDeclaresFleetSteps(spec);
                aStepCodeBelongsToOneLevel(spec);
                aRequiredStepCannotBeDeclined(spec);
                tree.refuse(spec);
                tree.refuseTakingFromAPeer(spec, managementCode);
                aPartnerIsTheProvidersPartner(spec);
                aPartnerIsNotDeclaredByTheTenantItFollows(spec);
                // A place hands nothing over: its origin does, where the
                // tenant's provider is, so a place has nothing to check.
                if (!places.contains(spec.code())) {
                    workIsHandedToAProvider(spec, managementCode);
                }
                // It parsed and it is being served, so a later refusal of the
                // same file is news rather than a repeat.
                refusals.applied(named);
                states.putIfAbsent(spec.code(), TenantState.State.COMING_UP);
                // A reason stands until it stops being true. Cleared here, at
                // the start of a retry, it was missing for as long as the
                // retry took — so a node asked mid-attempt said a failing
                // tenant had nothing to explain. A serving tenant's is cleared
                // now, because what is asked of it here is a new question;
                // one not serving keeps its reason until it comes up.
                TenantRuntime serving = runtimes.get(spec.code());
                if (serving != null) {
                    trouble.remove(spec.code());
                    trouble.remove("spec:" + named);
                    noticeRedeclaration(serving, spec);
                    settleWhatIsOwed(spec.code());
                    lookForADoor(spec.code());
                }
                if (serving == null) {
                    long began = System.nanoTime();
                    // Bounded across passes, not within one: how many
                    // validators a node holds at once is the same question
                    // whichever beat began the bring-up.
                    // What can be refused or waited out without holding
                    // anything is decided before the room is entered, so a
                    // declaration that can never come up says so while the
                    // room is full of ones that can.
                    decidedBeforeAnythingIsHeld(spec);
                    java.util.concurrent.Semaphore room = broughtUpRoom;
                    room.acquireUninterruptibly();
                    try {
                        bringUp(spec);
                    } finally {
                        room.release();
                    }
                    // Its work is offered to the steps the deployment
                    // performs from here on. After bring-up, because what is
                    // followed is the tenant's own database and there is none
                    // before it.
                    owe(spec.code(), "enrolling the deployment's processor",
                            () -> enrolTheProcessor(spec));
                    owe(spec.code(), "offering its work to the fleet",
                            () -> followForJoining(spec.code(), null));
                    states.put(spec.code(), TenantState.State.SERVING);
                    // Unless something it was owed is the reason standing
                    // against it now, which replaced whatever was there.
                    if (!owed.containsKey(spec.code())) {
                        trouble.remove(spec.code());
                    }
                    trouble.remove("spec:" + named);
                    factsOf(spec.code()).ifPresent(facts -> reached(TenantPoint.SERVING, facts));
                    reportedFailures.removeIf(k -> k.startsWith(named + ":"));
                    LOG.info("tenant up: code={} fhir={} pdi={} in {}ms",
                            spec.code(), spec.face(), spec.pdi(),
                            (System.nanoTime() - began) / 1_000_000);
                    // The shape is rolled up once the pass is done rather than
                    // per tenant: with several coming up at once, a rollup per
                    // bring-up prints a count that was true for nobody.
                }
            } catch (Throwable e) {
                // Throwable, not Exception: a missing OSGi wire
                // arrives as NoClassDefFoundError, and catching
                // only Exception let it kill the scanner thread
                // with no output at all — absence of a tenant and
                // absence of a reason.
                // Reported once per distinct failure. The scan
                // retries every couple of seconds, and a spec
                // that will never parse would otherwise write the
                // same stack until the disk filled — burying the
                // one line that mattered.
                // Two ways of not being up yet, and neither is a
                // fault: an upstream this tenant declares is not
                // serving, or storage somebody else provisions has
                // not arrived. Both are answered by the next scan.
                // A tenant whose storage went away while this was working on
                // it is being taken down, not failing to come up — and saying
                // the second sends a reader to the declaration, to the spec
                // file, and to whether the tenant is broken, none of which is
                // where the answer is. Nothing is wrong, so it is no state at
                // all: not COMING_UP, not FAILED, and not an ERROR per deleted
                // tenant, which teaches a reader to skip the level.
                String goingAway = codeOf(declaration).orElse(null);
                if (goingAway != null && failedOnStorage(e)
                        && storageIsGone(tenantDataSources.get(goingAway))) {
                    LOG.debug("tenant '{}' is being taken down; the work in flight for it "
                            + "stopped because its storage is gone", goingAway);
                    return;
                }
                boolean stillComing = e instanceof UpstreamNotReady
                        || e instanceof TenantDatabaseProvisioner.NotProvisionedYet;
                // The code is known when the spec parsed, which is
                // the case an operator asks about: a tenant that was
                // declared and did not come up. A declaration that never
                // parsed has no tenant to be a state of.
                // Declared whether or not it is served, for the reason given
                // where a parsed spec is: a spec the store refuses still
                // declares the tenant it names, so the tenant is reported as
                // failed rather than dropped from the list as though nobody
                // had asked for it.
                codeOf(declaration).ifPresent(declared::add);
                // Not over a tenant that is serving: a refused declaration
                // naming its code is a contradiction to report, not a reason
                // to call the tenant that is up a failure.
                codeOf(declaration).filter(code -> !runtimes.containsKey(code))
                        .ifPresent(code -> states.put(code,
                                stillComing
                                        ? TenantState.State.COMING_UP
                                        : TenantState.State.FAILED));
                // What an operator has to be told, kept where the
                // sweep can find it: a declaration that will never parse
                // has no tenant to be a state of, so it is named by
                // what it is called where it was written — which is what
                // somebody has to open to fix it.
                trouble.put(codeOf(declaration).orElse("spec:" + named),
                        new Trouble(stillComing
                                ? cloud.jengu.dbo.work.Failure.UNREACHABLE
                                : cloud.jengu.dbo.work.Failure.of(e),
                                withItsCauses(e)));
                if (stillComing) {
                    // Expected on the way up, so it is not an error
                    // and does not enter the suppression set: the
                    // next scan is where it resolves.
                    LOG.debug("{}", e.getMessage());
                    return;
                }
                String signature = named + ":" + e;
                if (reportedFailures.add(signature)) {
                    LOG.error("tenant bring-up failed: declaration={} (further identical "
                            + "failures suppressed until it changes)", named, e);
                }
            }
          });
        }
        for (String code : Set.copyOf(runtimes.keySet())) {
            // The management tenant is declared by configuration and is not in
            // this directory, so the loop that retracts undeclared tenants
            // would retract the thing recording retractions. A tenant whose
            // own work is still running is left to the first pass after it,
            // so a retraction never meets that tenant half-rebuilt.
            if (!declared.contains(code) && !code.equals(managementCode)
                    && !working.containsKey(code)) {
                takeDown(code, "the declaration was withdrawn");
            }
        }
        // A tenant nobody declares any more is not a tenant this runtime has a
        // state about: retraction is not a failure, and reporting it as one
        // would make every removal look like a fault.
        if (managementCode != null) {
            declared.add(managementCode);
        }
        lastDeclared = declared;
        settle();
        carryWhatWasAsked();
    }

    /** What carries work between tenants, through the zones they share. */
    private final Crossings crossings = new Crossings(new Crossings.Plane() {
        @Override
        public Set<String> serving() {
            return Set.copyOf(runtimes.keySet());
        }

        @Override
        public ZoneTree zones() {
            return zones;
        }

        @Override
        public Optional<cloud.jengu.dbo.runner.Lane> lane(String tenant, Set<String> steps) {
            return fleetLane(tenant, steps, Crossings.CARRIER);
        }

        @Override
        public void hold(String tenant, String crossing, String answer) {
            HeldAnswers.hold(tenantDataSources.get(tenant), crossing, answer);
        }

        @Override
        public boolean drop(String tenant, String crossing) {
            javax.sql.DataSource on = tenantDataSources.get(tenant);
            return on != null && HeldAnswers.drop(on, crossing);
        }

        @Override
        public Optional<cloud.jengu.dbo.core.api.seal.ParticipantKey> sealedTo(String tenant,
                String participant) {
            cloud.jengu.dbo.auth.TenantAuthority authority = authorities.get(tenant);
            return authority == null ? Optional.empty() : authority.participantKey(participant);
        }

        @Override
        public Optional<cloud.jengu.dbo.policy.PolicyObjectStore> store(String tenant) {
            TenantRuntime serving = runtimes.get(tenant);
            return serving != null
                    && serving.engine() instanceof cloud.jengu.dbo.policy.PolicyObjectStore store
                    ? Optional.of(store) : Optional.empty();
        }
    });

    /**
     * Each pass carries what tenants asked of each other since the last.
     *
     * <p>On the pass because it is the deployment's beat and the one place
     * every tenant and zone is read together. A crossing that cannot be
     * carried is released with why and tried again on a later pass; one that
     * throws is said and does not stop the pass that found it.
     */
    private void carryWhatWasAsked() {
        try {
            crossings.crossOnce();
        } catch (RuntimeException failed) {
            LOG.error("carrying work between tenants failed this pass", failed);
        }
    }

    /** What the last pass found declared, which is what the states are kept to. */
    private volatile Set<String> lastDeclared = Set.of();

    /**
     * What a pass concludes about the whole deployment: states and reasons
     * kept to what is declared, the step incidents, the rollup and the
     * record. Run at the end of every pass, and again by an asker once the
     * bring-ups it waited for are done, so what they brought up is counted.
     */
    private synchronized void settle() {
        Set<String> declared = lastDeclared;
        states.keySet().retainAll(declared);
        trouble.keySet().removeIf(key -> !declared.contains(key) && !key.startsWith("spec:")
                && !key.equals(SOURCE_TROUBLE));
        // Mandatory steps classify, they do not gate: a serving tenant
        // with a mandatory step nothing contributes keeps serving — its runs
        // queue — and the absence is an incident here, re-evaluated every
        // pass because the catalogue changes as modules and participants
        // come and go. The catalogue read is the COMPOSED one:
        // installed modules plus the steps participants introduced over a lane
        // into this tenant's own store — which is exactly how the platform's
        // steps satisfy a tenant's mandatory list when it connects over the
        // link rather than by installation.
        for (TenantRuntime runtime : runtimes.values()) {
            try {
                stepIncidents.observe(runtime.spec(),
                        new cloud.jengu.dbo.work.Introductions(runtime.engine(), steps)
                                .composedWith());
            } catch (RuntimeException faulty) {
                // A collision (one id, two declarers) or a broken record is
                // one tenant's fault to report, not a reason the other
                // tenants' classification stops running.
                LOG.error("step classification failed: tenant={} {}",
                        runtime.spec().code(), faulty.getMessage());
            }
        }
        stepIncidents.retain(runtimes.keySet());
        rollup();
        recordServing();
    }

    /**
     * The work a pass began for one tenant, by its code — or by the name of a
     * declaration that names none — until it is finished.
     */
    private final Map<String, java.util.concurrent.CompletableFuture<Void>> working =
            new ConcurrentHashMap<>();

    /**
     * Begins one tenant's work on a thread of its own, unless that tenant's
     * work from an earlier pass is still running, in which case the pass
     * after it looks again. One at a time per tenant, so two passes never
     * bring the same tenant up twice; any number of tenants at once, so none
     * waits on another's.
     */
    private void begin(String key, Runnable work) {
        java.util.concurrent.CompletableFuture<Void> done =
                new java.util.concurrent.CompletableFuture<>();
        if (working.putIfAbsent(key, done) != null) {
            return;
        }
        Thread.ofVirtual().name("dbo-tenant-" + key).start(() -> {
            try {
                work.run();
            } catch (Throwable escaped) {
                // Whatever the work did not catch for itself, for the reason
                // given where several bring-ups used to run together: a
                // virtual thread that dies takes its reason with it.
                LOG.error("bring-up died with nothing catching it: work={}", key, escaped);
            } finally {
                working.remove(key, done);
                done.complete(null);
            }
        });
    }

    /** Every tenant's work begun so far, finished. */
    private void awaitBringUps() {
        for (java.util.concurrent.CompletableFuture<Void> one : List.copyOf(working.values())) {
            awaited(one);
        }
    }

    /** One tenant's work, if any is running, finished. */
    private void awaitBringUp(String code) {
        java.util.concurrent.CompletableFuture<Void> one = working.get(code);
        if (one != null) {
            awaited(one);
        }
    }

    private static void awaited(java.util.concurrent.CompletableFuture<Void> one) {
        try {
            one.get();
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException impossible) {
            // completed normally by construction; the work's failures are its own
        }
    }

    /**
     * Per serving tenant, the mandatory steps nothing has contributed — the
     * operator's incident read. A tenant absent here has no open step
     * incident; the tenant itself is never taken down for one.
     */
    public Map<String, Set<String>> stepIncidents() {
        return stepIncidents.byTenant();
    }

    /**
     * Serves the runtime's own state at {@code /runtime/tenants}.
     *
     * <p>Registered only when a token is configured, so a deployment that has
     * not decided who may ask does not have a surface to be asked through —
     * the same posture as the tenant endpoints, which refuse without an
     * authority rather than serving openly.
     *
     * <p>Cross-tenant on purpose, and therefore <b>not</b> a tenant's to reach:
     * the codes this answers with are other tenants' existence, which no tenant
     * credential may buy. It is a deployment-level answer to a
     * deployment-level question, and the token is the deployment's.
     */
    public void serveRuntimeState(String opsToken) {
        if (opsToken == null || opsToken.isBlank()) {
            return;
        }
        byte[] expected = opsToken.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        sharedServer.createContext("/runtime/tenants", opsGuarded(expected, () -> {
            // Written through the wire rather than concatenated, because one of
            // these fields is prose. A code and a state are constrained enough
            // to paste into JSON by hand; a sentence assembled from whatever a
            // declaration happens to name is not, and the first quote in one
            // would produce a body nobody could parse.
            Map<String, String> differently = redeclarations();
            List<Map<String, Object>> rows = new java.util.ArrayList<>();
            for (TenantState state : tenantStates()) {
                Map<String, Object> row = new java.util.LinkedHashMap<>();
                row.put("code", state.code());
                row.put("state", state.state().wire());
                // The sentence this store already has, not a classification to
                // re-derive: whoever declared the tenant would otherwise diff
                // it themselves and hold a second opinion about this store's
                // own state.
                //
                // Always present, empty where the tenant serves what was
                // declared. Left out instead, a reader cannot tell a tenant
                // with nothing wrong from a deployment too old to answer the
                // question, and those two want opposite actions.
                row.put("declaredDifferently", differently.getOrDefault(state.code(), ""));
                // Why a tenant that is not serving is not, in the words the
                // bring-up already chose. A state alone answers "is anything
                // wrong" and leaves "what" to somebody reading this node's log,
                // which an operator asking from outside does not have. Present
                // and empty for a tenant with nothing to explain, for the
                // same reason as the field above.
                Trouble why = trouble.get(state.code());
                row.put("why", why == null ? "" : why.reason());
                // What the database made of this tenant's writes beside what
                // the toolchain made of them. Counted on every write since the
                // comparison was built and readable only from inside the
                // process until now — which is the whole difficulty with it,
                // because the case for the database deciding anything rests on
                // this number and nobody could see it.
                //
                // notHeld is the one to read first. It counts writes that were
                // not compared at all, because the tenant holds no expanded
                // rows for what was written — so the database is not answering
                // those, which is a different thing from agreeing about them
                // and reads the same in any summary that only counts
                // disagreements.
                TenantRuntime serving = runtimes.get(state.code());
                if (serving != null && serving.store() != null) {
                    row.put("answeredBesideTheToolchain",
                            serving.store().answeredBesideTheToolchain());
                }
                // On a place, what it holds that its tenant does not: what its
                // retention waits on, and how long it has waited. A place cut
                // off for weeks reads as healthy by every other field here.
                javax.sql.DataSource placeDb = tenantDataSources.get(state.code());
                if (serving != null && places.contains(state.code()) && placeDb != null) {
                    try {
                        cloud.jengu.dbo.tenant.api.PlaceHoldings.Holdings holdings =
                                holdingsOf(state.code(), serving, placeDb);
                        Map<String, Object> held = said(holdings.alone(),
                                holdings.aloneByType());
                        held.put("oldestAge", holdings.alone().oldest() == null ? ""
                                : java.time.Duration.between(holdings.alone().oldest(),
                                        java.time.Instant.now()).toString());
                        held.put("unbounded", holdings.unbounded());
                        // What the tenant declined stays here for good, and the
                        // tenant's trail is the only other place it is said.
                        cloud.jengu.dbo.postgres.KeptOnThePlace kept =
                                cloud.jengu.dbo.postgres.KeptOnThePlace.in(placeDb,
                                        versions.require(serving.spec().face()).domain());
                        Map<String, Object> declined = new java.util.LinkedHashMap<>();
                        declined.put("records", kept.records());
                        declined.put("types", kept.types());
                        declined.put("since", kept.since() == null ? "" : kept.since().toString());
                        held.put("declined", declined);
                        row.put("heldHereAlone", held);
                        // Beside it, what fills a place's disk in steady
                        // state: what the coming sweeps remove, and when.
                        row.put("heldElsewhereNotYetLetGo", said(holdings.elsewhere(),
                                holdings.elsewhereByType()));
                        Map<String, Object> retention = new java.util.LinkedHashMap<>();
                        retention.put("lastSwept", holdings.lastSwept() == null ? ""
                                : holdings.lastSwept().toString());
                        retention.put("nextSweep", holdings.nextSweep() == null ? ""
                                : holdings.nextSweep().toString());
                        row.put("retention", retention);
                    } catch (RuntimeException unread) {
                        row.put("heldHereAlone", Map.of("unread",
                                String.valueOf(unread.getMessage())));
                    }
                }
                rows.add(row);
            }
            return cloud.jengu.dbo.core.wire.RecordWire.write(Map.of("tenants", rows));
        }));
        // The node's inventory, beside its tenants and under the same token.
        // What is INSTALLED here never leaves the node any other way: a
        // participant's declarations are records in a tenant's store whatever
        // node it runs on, but the modules a node carries are the node's
        // alone, and they cannot travel through the introduction door — a
        // step declared by both doors is a collision by design, which two
        // nodes carrying the same modules would hit at once. So this is
        // descriptive, an inventory a deployment unions across its nodes,
        // and never a second declaration of anything.
        sharedServer.createContext("/runtime/catalogue", opsGuarded(expected, () -> {
            List<Map<String, Object>> installed = new java.util.ArrayList<>();
            for (String id : steps.ids()) {
                steps.byId(id).ifPresent(step -> {
                    Map<String, Object> row = new java.util.LinkedHashMap<>();
                    row.put("id", step.id().toString());
                    row.put("version", step.version());
                    row.put("reads", new java.util.TreeSet<>(step.reads()));
                    row.put("writes", new java.util.TreeSet<>(step.writes()));
                    step.overridable().ifPresent(by -> row.put("overridable", by));
                    installed.add(row);
                });
            }
            return cloud.jengu.dbo.core.wire.RecordWire.write(Map.of("steps", installed));
        }));
        // What the deployment does for every tenant, as the one answering for
        // it reads it: which tenants have not authorised what is done to them,
        // which rows run without that, which disagree with their trail, and
        // which of the application's beans wait for a step nobody declared.
        // Counts and the deployment's own rows, never a tenant's records: what
        // was opened, and of whom, is in the tenant's own account at its
        // register door.
        sharedServer.createContext("/runtime/fleet", opsGuarded(expected, () -> {
            List<Map<String, Object>> tenants = new java.util.ArrayList<>();
            for (String code : new java.util.TreeSet<>(runtimes.keySet())) {
                Map<String, Object> row = new java.util.LinkedHashMap<>();
                row.put("code", code);
                row.put("declined", List.copyOf(new java.util.TreeSet<>(declinedBy(code))));
                fleetRegisterChanged(code).ifPresent(changed ->
                        row.put("changedSinceAuthorised", changed));
                row.put("unapproved", unapprovedRows(code).stream()
                        .map(unapproved -> unapproved.partOf() != null
                                ? unapproved.step() + " (part of " + unapproved.partOf() + ")"
                                : unapproved.slot() == null
                                ? unapproved.step() + " (" + unapproved.by() + ")"
                                : unapproved.step() + "/" + unapproved.slot())
                        .toList());
                row.put("withheld", List.copyOf(withheldFrom(code)));
                row.put("unauthorisedIncidents", unapprovedProcessing(code).size());
                row.put("disagreements", fleetDisagreements(code).size());
                tenants.add(row);
            }
            Map<String, Object> answer = new java.util.LinkedHashMap<>();
            answer.put("steps", List.copyOf(new java.util.TreeSet<>(fleetStepCodes)));
            answer.put("awaitingDeclaration", List.copyOf(new java.util.TreeSet<>(
                    awaitingDeclaration())));
            answer.put("tenants", tenants);
            return cloud.jengu.dbo.core.wire.RecordWire.write(answer);
        }));
        // One fleet step's work in every tenant, as the deployment answering
        // for it reads it: for work that lasts, opened for a request the
        // deployment names, where each tenant stands with it and who said so —
        // the acts recorded under it, never the tenant's records.
        sharedServer.createContext("/runtime/fleet/steps/", opsGuardedAt(expected, exchange -> {
            String step = exchange.getRequestURI().getPath()
                    .substring("/runtime/fleet/steps/".length());
            String request = query(exchange, "notice");
            if (step.isBlank() || request == null || !fleetStepCodes.contains(step)) {
                return null;
            }
            List<Map<String, Object>> tenants = new java.util.ArrayList<>();
            for (String code : new java.util.TreeSet<>(runtimes.keySet())) {
                if (code.equals(managementCode)) {
                    continue;
                }
                cloud.jengu.dbo.core.api.ObjectStore held = runStores.get(code);
                if (held == null) {
                    continue;
                }
                cloud.jengu.dbo.work.Runs runs = new cloud.jengu.dbo.work.Runs(held);
                Map<String, Object> row = new java.util.LinkedHashMap<>();
                row.put("tenant", code);
                java.util.Optional<cloud.jengu.dbo.work.Run> work =
                        runs.byKey(step + "/" + request);
                if (work.isEmpty()) {
                    row.put("status", "not-opened");
                    tenants.add(row);
                    continue;
                }
                cloud.jengu.dbo.work.Run run = work.get();
                row.put("status", run.status().wire());
                if (run.milestone() != null) {
                    row.put("stage", run.milestone().name());
                }
                if (run.statusReason() != null) {
                    row.put("because", run.statusReason());
                }
                if (run.authored() != null) {
                    row.put("opened", run.authored().toString());
                }
                List<Map<String, Object>> said = new java.util.ArrayList<>();
                for (cloud.jengu.dbo.work.Run act : runs.items(run)) {
                    if (!cloud.jengu.dbo.work.Runs.ACTS.equals(act.process())) {
                        continue;
                    }
                    Map<String, Object> one = new java.util.LinkedHashMap<>();
                    one.put("act", act.step());
                    if (act.assignment() != null && act.assignment().claimant() != null) {
                        one.put("by", act.assignment().claimant());
                    }
                    if (act.assignment() != null && act.assignment().note() != null) {
                        one.put("because", act.assignment().note());
                    }
                    if (act.authored() != null) {
                        one.put("at", act.authored().toString());
                    }
                    said.add(one);
                }
                said.sort(java.util.Comparator.comparing(one -> String.valueOf(one.get("at"))));
                row.put("said", said);
                tenants.add(row);
            }
            Map<String, Object> answer = new java.util.LinkedHashMap<>();
            answer.put("step", step);
            answer.put("notice", request);
            answer.put("tenants", tenants);
            return cloud.jengu.dbo.core.wire.RecordWire.write(answer);
        }));
        LOG.info("runtime state: serving /runtime/tenants, /runtime/catalogue and /runtime/fleet");
    }

    /** The actor an erasure asked at the door is recorded under. */
    public static final String ERASER = "holder-of-the-erasure-token";

    /** Where erasure is asked for: {@code POST /runtime/erase/<code>}. */
    public static final String ERASE_PATH = "/runtime/erase";

    /**
     * Serves erasure at {@code POST /runtime/erase/<code>}, behind a token of
     * its own.
     *
     * <p><b>Its own token, not the operator's.</b> The ops token answers what a
     * node serves and carries — questions whose worst answer is a disclosure
     * about the deployment. Erasure is the one act here that cannot be undone,
     * so a deployment gives it to whoever it chooses separately, and one that
     * has not chosen has no door to it at all: unset, nothing is registered,
     * and the only way to erase is from inside the process.
     *
     * <p><b>A reason, every time.</b> The body names why
     * ({@code {"reason":"..."}}), and the reason is what the erasure's run in
     * the management tenant records beside who asked — a drop with no account
     * of itself is the record nobody can answer for later.
     *
     * <p><b>Never a tenant still declared.</b> A declaration is the deployment
     * saying a tenant should be served; erasing one would be undone by the
     * next pass bringing up an empty tenant under the same code, which reads
     * as data loss rather than as erasure. So the order is the one the
     * tenant's life already has: retract it, then erase it. Refused with 409,
     * naming the code. The management tenant is refused the same way, for the
     * reason {@link #erase} gives.
     *
     * <p><b>Idempotent.</b> Erasing a tenant that is already gone does the same
     * thing again — the drop is of a database that may not exist — and
     * answers the same, so an operator whose first request timed out can ask
     * again without having to find out first whether it happened.
     */
    public void serveErasure(String eraseToken) {
        if (eraseToken == null || eraseToken.isBlank()) {
            return;
        }
        byte[] expected = eraseToken.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        sharedServer.createContext(ERASE_PATH, exchange -> {
            try {
                String presented = exchange.getRequestHeaders().getFirst("Authorization");
                byte[] offered = presented == null || !presented.startsWith("Bearer ")
                        ? new byte[0]
                        : presented.substring(7).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (!java.security.MessageDigest.isEqual(expected, offered)) {
                    respond(exchange, 401, "{\"error\":\"unauthorized\"}");
                    return;
                }
                if (!"POST".equals(exchange.getRequestMethod())) {
                    respond(exchange, 405, "{\"error\":\"invalid_request\"}");
                    return;
                }
                String path = exchange.getRequestURI().getPath();
                String code = path.length() > ERASE_PATH.length() + 1
                        ? path.substring(ERASE_PATH.length() + 1) : "";
                Object body;
                try {
                    body = cloud.jengu.dbo.core.wire.RecordWire.read(new String(
                            exchange.getRequestBody().readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8));
                } catch (RuntimeException unreadable) {
                    body = null;
                }
                String reason = body instanceof Map<?, ?> said && said.get("reason") != null
                        ? String.valueOf(said.get("reason")).trim() : "";
                ErasureAsked asked = askToErase(code, reason);
                Map<String, Object> answer = new java.util.LinkedHashMap<>();
                answer.put("code", code);
                if (asked.refusal() != null) {
                    answer.put("error", "invalid_request");
                    answer.put("error_description", asked.refusal());
                } else {
                    answer.put("erased", Boolean.TRUE);
                    answer.put("reason", reason);
                }
                respond(exchange, asked.status(),
                        cloud.jengu.dbo.core.wire.RecordWire.write(answer));
            } finally {
                exchange.close();
            }
        });
        LOG.info("erasure: serving {}/<code> behind its own token", ERASE_PATH);
    }

    /** What the erasure door decided: a status, and a refusal's reason where it refused. */
    record ErasureAsked(int status, String refusal) {
    }

    /**
     * The erasure door's decision, apart from HTTP: who may is the token's
     * business, and everything after it is here.
     */
    ErasureAsked askToErase(String code, String reason) {
        if (!TenantSpec.isCode(code)) {
            return new ErasureAsked(400, "'" + code + "' is not a tenant code, so there is "
                    + "nothing it could name to erase");
        }
        if (reason == null || reason.isBlank()) {
            return new ErasureAsked(400, "an erasure states its reason, and the run that "
                    + "records it keeps the reason beside who asked: send {\"reason\":\"...\"}");
        }
        if (code.equals(managementCode)) {
            return new ErasureAsked(409, "'" + code + "' is the management tenant, which holds "
                    + "the record of every erasure");
        }
        boolean declared;
        synchronized (this) {
            declared = declaredNow().stream().map(TenantRuntimeManager::codeOf)
                    .anyMatch(named -> named.filter(code::equals).isPresent());
        }
        if (declared) {
            return new ErasureAsked(409, "'" + code + "' is still declared, and the next pass "
                    + "would bring it up again, empty, under the same code. Retract it first: "
                    + "remove its declaration, and erase it once it is no longer served");
        }
        // Whoever holds the erasure token, named as that: the token is the
        // whole of what is known about the asker, and the run says so rather
        // than recording the scan loop's "system".
        cloud.jengu.dbo.core.api.Caller.set(ERASER);
        try {
            erase(code, reason);
        } finally {
            cloud.jengu.dbo.core.api.Caller.clear();
        }
        return new ErasureAsked(200, null);
    }

    /**
     * A deployment-level answer behind the deployment's token: GET only, the
     * token compared in constant time, and a refusal that says nothing about
     * what it is refusing to show.
     */
    private com.sun.net.httpserver.HttpHandler opsGuarded(byte[] expected,
            java.util.function.Supplier<String> answer) {
        return exchange -> {
            try {
                String presented = exchange.getRequestHeaders().getFirst("Authorization");
                byte[] offered = presented == null || !presented.startsWith("Bearer ")
                        ? new byte[0]
                        : presented.substring(7).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (!java.security.MessageDigest.isEqual(expected, offered)) {
                    respond(exchange, 401, "{\"error\":\"unauthorized\"}");
                    return;
                }
                if (!"GET".equals(exchange.getRequestMethod())) {
                    respond(exchange, 405, "{\"error\":\"invalid_request\"}");
                    return;
                }
                respond(exchange, 200, answer.get());
            } finally {
                exchange.close();
            }
        };
    }

    /**
     * The same guard, for an answer that reads its own address: null answers
     * as nothing found there.
     */
    private com.sun.net.httpserver.HttpHandler opsGuardedAt(byte[] expected,
            java.util.function.Function<com.sun.net.httpserver.HttpExchange, String> answer) {
        return exchange -> {
            try {
                String presented = exchange.getRequestHeaders().getFirst("Authorization");
                byte[] offered = presented == null || !presented.startsWith("Bearer ")
                        ? new byte[0]
                        : presented.substring(7).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (!java.security.MessageDigest.isEqual(expected, offered)) {
                    respond(exchange, 401, "{\"error\":\"unauthorized\"}");
                    return;
                }
                if (!"GET".equals(exchange.getRequestMethod())) {
                    respond(exchange, 405, "{\"error\":\"invalid_request\"}");
                    return;
                }
                String body = answer.apply(exchange);
                respond(exchange, body == null ? 404 : 200,
                        body == null ? "{\"error\":\"not_found\"}" : body);
            } finally {
                exchange.close();
            }
        };
    }

    /** One query parameter, decoded, or null. */
    private static String query(com.sun.net.httpserver.HttpExchange exchange, String name) {
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null) {
            return null;
        }
        for (String pair : raw.split("&")) {
            int at = pair.indexOf('=');
            if (at > 0 && pair.substring(0, at).equals(name)) {
                return java.net.URLDecoder.decode(pair.substring(at + 1),
                        java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status,
            String body) throws IOException {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    /**
     * What these declarations would do to the tenants they name, without
     * doing any of it.
     *
     * <p>The classification was reachable only from inside the sweep, which
     * applies what it classifies in the same pass — so "is this a rebuild"
     * could be asked only by causing one. It is a pure function of two
     * declarations; what was missing was somewhere to ask it from.
     *
     * <p>Reads {@code runtimes} and writes nothing: not what the sweep has
     * noticed, not the trouble a cold change would raise when it is really
     * attempted, and no record of having been asked.
     */
    List<ConfigurationHandler.Classified> classify(
            List<cloud.jengu.dbo.sync.ConfigApplication.Declared> declarations) {
        List<ConfigurationHandler.Classified> said = new java.util.ArrayList<>();
        for (cloud.jengu.dbo.sync.ConfigApplication.Declared declaration : declarations) {
            TenantSpec proposed;
            try {
                proposed = TenantSpec.parse(new String(declaration.payload(),
                        java.nio.charset.StandardCharsets.UTF_8));
            } catch (RuntimeException notATenant) {
                // Said rather than skipped: a caller who previewed a set and
                // got fewer answers than declarations would have to work out
                // which one this store did not understand.
                said.add(new ConfigurationHandler.Classified(declaration.name(),
                        "not-a-tenant", List.of(),
                        "this is not a tenant declaration, so there is nothing here to "
                                + "classify: " + notATenant.getMessage()));
                continue;
            }
            TenantRuntime serving = runtimes.get(proposed.code());
            if (serving == null) {
                said.add(new ConfigurationHandler.Classified(declaration.name(), "new",
                        List.of(), "no tenant '" + proposed.code() + "' is served here, so "
                                + "this would build one rather than change one"));
                continue;
            }
            SpecChange change = SpecChange.between(serving.spec(), proposed);
            if (!change.any()) {
                said.add(new ConfigurationHandler.Classified(declaration.name(), "unchanged",
                        List.of(), "nothing in this declaration differs from what tenant '"
                                + proposed.code() + "' is serving"));
                continue;
            }
            said.add(new ConfigurationHandler.Classified(declaration.name(),
                    change.kind().name().toLowerCase(java.util.Locale.ROOT),
                    change.fields(), change.says()));
        }
        return List.copyOf(said);
    }

    /**
     * One step code belongs to one level, and a tenant claiming the
     * deployment's is refused naming both sides.
     *
     * <p><b>This is the invariant the joining design rests on</b>, and it has
     * to hold before anything joins work rather than after. A code declared at
     * both levels is a run two schedulers reach for: the tenant's own lane
     * offers it by conditional write, the deployment's queue hands it to a
     * consumer, and both are correct about a run only one of them should have
     * seen. That is the failure this store already describes for two sites of
     * one tenant, where the deadline passing and the report being in flight
     * are both true — and a declaration is a far cheaper place to see it.
     *
     * <p>It reads the deployment's side from what the management tenant
     * declared and the tenant's side from the declaration in hand, so it
     * answers for a tenant that arrives after the deployment said what it
     * performs AND for one that was already serving when it did: the sweep
     * re-reads every declaration each pass, so a deployment that grows a code
     * a serving tenant offers is refused on the next one, against that tenant,
     * by name. The tenant keeps serving while it is refused — what is wrong is
     * the pair of declarations, and taking a tenant down for a contradiction
     * it may not have caused would be the store punishing the wrong side.
     */
    private void aStepCodeBelongsToOneLevel(TenantSpec spec) {
        if (fleetStepCodes.isEmpty()) {
            return;
        }
        List<String> both = spec.steps().stream()
                .map(TenantSpec.Step::code)
                .filter(fleetStepCodes::contains)
                .sorted()
                .toList();
        if (both.isEmpty()) {
            return;
        }
        throw new IllegalArgumentException("tenant '" + spec.code() + "' offers " + both
                + " under 'steps', and the deployment declares the same "
                + (both.size() == 1 ? "code" : "codes") + " under 'fleetSteps' in the "
                + "management tenant '" + managementCode + "'. A step code belongs to ONE "
                + "level: a run of it would be offered on this tenant's own lane and handed "
                + "to the deployment's consumer, and both would be right about a run only "
                + "one of them should have seen. Rename one of them, or drop it from the "
                + "side that should not perform it.");
    }

    /**
     * What a tenant may decline, and what it may not.
     *
     * <p>Most of a deployment's steps are admitted by saying nothing and
     * declined by one line. A few are <b>required</b>, and the refusal is per
     * system rather than per step: declining one means not being a tenant here.
     * Refused at the declaration, naming the step and saying where the
     * requirement is written, because an agreement a tenant can leave by
     * editing its own file is not an agreement.
     *
     * <p>Said where the levels already meet, beside the rule that one code
     * belongs to one level — both are the same kind of contradiction between
     * two files, and a reader looking for one will find the other.
     */
    private void aRequiredStepCannotBeDeclined(TenantSpec spec) {
        List<String> refusedAnyway = spec.declines().stream()
                .filter(requiredStepCodes::contains)
                .sorted()
                .toList();
        if (refusedAnyway.isEmpty()) {
            return;
        }
        throw new IllegalArgumentException("tenant '" + spec.code() + "' declines "
                + refusedAnyway + ", and the deployment requires "
                + (refusedAnyway.size() == 1 ? "it" : "them") + ": a required step is agreed "
                + "by joining, so declining one is declining to be a tenant here rather than "
                + "a setting. It is declared required in the management tenant '"
                + managementCode + "', which is where the set of them can be read before "
                + "anybody joins.");
    }

    /**
     * A partner is the service provider's, and a deployment has one provider.
     *
     * <p>Every partner of this deployment is carried work through its
     * provider, and a regular tenant trusts the provider and nobody it has
     * not been told of — so a tenant naming anything else as whose partner it
     * is names a relation this deployment does not have.
     */
    private void aPartnerIsTheProvidersPartner(TenantSpec spec) {
        if (spec.partnerOf() == null || spec.partnerOf().equals(managementCode)) {
            return;
        }
        throw new IllegalArgumentException("tenant '" + spec.code() + "' says it is a partner "
                + "of '" + spec.partnerOf() + "', and "
                + (managementCode == null ? "this deployment has no service provider"
                        : "this deployment's service provider is '" + managementCode + "'")
                + ". A partner is carried work by the provider, so it is the provider's "
                + "partner or nobody's");
    }

    /**
     * A deployment with no provider would carry a row nobody could act on,
     * and a row handing a provider's work to itself grants nobody anything
     * new.
     *
     * @param provider the deployment's service provider, or null where it has none
     */
    static void workIsHandedToAProvider(TenantSpec spec, String provider) {
        List<String> handed = spec.steps().stream()
                .filter(TenantSpec.Step::handsToProvider).map(TenantSpec.Step::code).toList();
        if (handed.isEmpty()) {
            return;
        }
        if (provider == null) {
            throw new IllegalArgumentException("tenant '" + spec.code() + "' hands " + handed
                    + " to the provider, and this deployment has no service provider to take it");
        }
        if (provider.equals(spec.code())) {
            throw new IllegalArgumentException("the service provider '" + spec.code()
                    + "' hands " + handed + " to the provider, which is itself: its own "
                    + "people work it already. Remove handsTo");
        }
    }

    /**
     * A tenant no longer names who may follow its work. A partner follows a
     * tenant only because the provider's process hands it work, named on the
     * tenant's register where the tenant may decline it — so a tenant naming
     * its own would be a second way in that the register does not show.
     */
    private static void aPartnerIsNotDeclaredByTheTenantItFollows(TenantSpec spec) {
        if (spec.managedBy() == null) {
            return;
        }
        throw new IllegalArgumentException("tenant '" + spec.code() + "' names '"
                + spec.managedBy() + "' under managedBy, which is retired: a partner follows a "
                + "tenant only as one the service provider's process hands work to, named on "
                + "the tenant's register by the provider's delegatesTo. Remove managedBy");
    }

    /**
     * Which partner a token the provider's authority issued is, for this
     * tenant, or empty where this tenant does not admit it.
     *
     * <p>Asked per token rather than decided when the trust was made, because
     * every part of the answer moves under a serving tenant: a provider names
     * or drops a partner, a tenant declines a step or has not authorised a
     * row that may not run until it has. A service's credential only — the
     * client is the subject — and only a tenant that declares itself the
     * provider's partner, named on a row of this tenant's register that its
     * work is not withheld from.
     */
    private Optional<String> admittedPartner(String tenant, Object claims) {
        if (!(claims instanceof Map<?, ?> said) || !(said.get("sub") instanceof String client)
                || !client.equals(said.get("client_id")) || !partners.contains(client)) {
            return Optional.empty();
        }
        Set<String> withheld = withheldFrom(tenant);
        boolean named = fleetRegister(tenant).stream()
                .filter(row -> !withheld.contains(row.step()))
                .anyMatch(row -> row.subProcessors().contains(client));
        return named ? Optional.of(client) : Optional.empty();
    }

    /**
     * What a person of the provider reaches in this tenant: the steps whose
     * work it hands the provider under a row that stands now, or empty where
     * there are none and the person is not admitted at all.
     */
    private Optional<cloud.jengu.dbo.auth.TenantAuthority.Handed> handedToPeople(String tenant) {
        TenantRuntime serving = runtimes.get(tenant);
        if (serving == null) {
            return Optional.empty();
        }
        List<String> steps = serving.spec().steps().stream()
                .filter(TenantSpec.Step::handsToProvider)
                .map(TenantSpec.Step::code)
                .filter(step -> handedToOf(tenant, step) != null)
                .toList();
        return steps.isEmpty() ? Optional.empty()
                : Optional.of(new cloud.jengu.dbo.auth.TenantAuthority.Handed(managementCode,
                        steps));
    }

    /** The declarations that parse; one that does not is refused where it is begun. */
    private static List<TenantSpec> parsedOf(
            List<cloud.jengu.dbo.sync.ConfigApplication.Declared> declarations) {
        List<TenantSpec> parsed = new java.util.ArrayList<>();
        for (cloud.jengu.dbo.sync.ConfigApplication.Declared declaration : declarations) {
            try {
                parsed.add(TenantSpec.parse(new String(declaration.payload(),
                        java.nio.charset.StandardCharsets.UTF_8)));
            } catch (RuntimeException refusedWhereItIsBegun) {
                // Said by the bring-up that parses it again, by name.
            }
        }
        return parsed;
    }

    /** The tenant a spec file declares, when it parses — for a state to belong to. */
    private static Optional<String> codeOf(
            cloud.jengu.dbo.sync.ConfigApplication.Declared declaration) {
        String text = new String(declaration.payload(), java.nio.charset.StandardCharsets.UTF_8);
        try {
            return Optional.of(TenantSpec.parse(text).code());
        } catch (Exception refused) {
            // A declaration the store refuses still names the tenant it is
            // about, and that tenant is the one somebody asks after. Reading
            // the code without the rest of the spec keeps a refused tenant on
            // the runtime's list as failed, rather than missing from it.
            try {
                String code = Json.strOpt(Json.parse(text), "code");
                return TenantSpec.isCode(code) ? Optional.of(code) : Optional.empty();
            } catch (Exception unreadable) {
                return Optional.empty();
            }
        }
    }

    /**
     * What each serving tenant is declared as, where that differs from what it
     * was built from. A tenant absent here is serving exactly what somebody
     * declared.
     */
    private final Map<String, SpecChange> redeclared = new ConcurrentHashMap<>();

    /**
     * Per serving tenant, how its declaration now differs from what it is
     * serving — in the words somebody deciding what to do about it needs.
     *
     * <p>Empty is the ordinary answer and the reassuring one: it means every
     * serving tenant is serving what was declared, which nobody could ask
     * before. A declaration used to be read once, at mount, so a changed spec
     * was neither applied nor refused nor reported, and the only way to change
     * a live tenant was to withdraw it — dropping its surfaces, its lanes and
     * its dependents' streams to alter one field.
     */
    public Map<String, String> redeclarations() {
        Map<String, String> saying = new java.util.TreeMap<>();
        redeclared.forEach((code, change) -> saying.put(code, change.says()));
        return Map.copyOf(saying);
    }

    /**
     * Notices that a serving tenant is declared differently, and says what
     * kind of difference it is.
     *
     * <p>Noticing is all this does. What can be absorbed while serving and
     * what has to be rebuilt are applied where the tenant is built; what
     * cannot be had at all is refused here, by name, because a cold change
     * that is silently ignored is a deployment believing something about
     * itself that is not true.
     */
    private void noticeRedeclaration(TenantRuntime serving, TenantSpec declared) {
        SpecChange change = SpecChange.between(serving.spec(), declared);
        if (!change.any()) {
            redeclared.remove(declared.code());
            return;
        }
        SpecChange before = redeclared.put(declared.code(), change);
        if (change.kind() == SpecChange.Kind.COLD) {
            // A person's, and not a retry's: it will read the same way on
            // every pass until somebody decides.
            trouble.put(declared.code(), new Trouble(cloud.jengu.dbo.work.Failure.RECORD,
                    "declared differently from what it serves — " + change.says()));
            if (!change.equals(before)) {
                // Once per distinct difference. The scan comes round every
                // couple of seconds, and a line per pass would bury the one
                // that mattered.
                LOG.info("tenant {} is declared differently from what it serves: {}",
                        declared.code(), change.says());
            }
            return;
        }
        if (change.kind() == SpecChange.Kind.HOT) {
            // A hot change is one the tenant takes where it stands, and that
            // has to mean taking it — a field classified hot and then merely
            // remembered is the no-op the classification exists to prevent.
            if (declared.faceRoot() && !serving.spec().faceRoot()) {
                FaceRoot.load(declared, serving.engine(), serving.store(), serving.grain());
            }
            // Nothing this tenant is made of changes, so nothing is rebuilt:
            // the runtime carries the declaration it answers about, and it
            // answers about the new one from here.
            runtimes.put(declared.code(), new TenantRuntime(declared, serving.engine(),
                    serving.store(), serving.feed(), serving.definitionsFeed(),
                    serving.endpoint(), serving.grain(), serving.replication(),
                    serving.blobs(), serving.authority()));
            selfStarting(declared.code())
                    .ifPresent(starting -> starting.redeclared(selfStartingSteps(declared)));
            StepWatches watching = watches.get(declared.code());
            if (watching != null) {
                watching.redeclared(selfStartingSteps(declared));
            }
            redeclared.remove(declared.code());
            LOG.info("tenant {} took a change where it stands: {}",
                    declared.code(), change.says());
            return;
        }
        // Not through the bring-up room. The room bounds what a node holds on
        // top of the tenants it serves, and a rebuild adds nothing to that: it
        // takes the serving tenant down before it builds the new one, so the
        // validator it builds stands where the old one stood, and the count is
        // what it was. Queued in the room, a change to one serving tenant
        // waited for the bring-ups of tenants it has nothing to do with —
        // minutes each when their storage was slow — and a clinic told to stop
        // streaming from its zone went on streaming from it all that time.
        rebuild(serving, declared, change);
    }

    /**
     * A serving tenant, rebuilt from the declaration it now has.
     *
     * <p>Not a retraction, and the difference is the point: nothing is
     * recorded as withdrawn, the database, the lanes and their cursors stay
     * exactly where they are, and the dependents streaming from this tenant
     * are wired again rather than left holding a feed on a pool that has
     * closed. What does stop, for as long as this takes, is the tenant's HTTP
     * surface — a rebuild is a remount, and saying otherwise would be
     * describing something this does not do.
     *
     * <p>It has to go down first. The container registers a tenant's services
     * when it comes up and unregisters them when it goes, so mounting over a
     * tenant that is still up would register a second set and leak the first:
     * a registry with two of everything, which resolves, publishes and then
     * answers from whichever one a caller happened to get.
     *
     * <p>What can be checked before anything is torn down, is: a declaration
     * naming a face nothing serves, or asking a face for what it does not
     * offer, is refused with the tenant still running. Past that point a
     * rebuild that fails leaves the tenant down with its reason in the ledger,
     * and the declaration is what has to be fixed — the same as for a tenant
     * that never came up.
     */
    private void rebuild(TenantRuntime serving, TenantSpec declared, SpecChange change) {
        String code = declared.code();
        FhirVersion version = versions.require(declared.face());
        FaceRequirements.refuseUnservable(declared, version.face());
        // A tenant that now streams from somebody who is not up yet is a wait,
        // not a rebuild. Checking here rather than inside the mount is the
        // difference between waiting and being taken down: past the teardown
        // the same refusal leaves the tenant unmounted until its upstream
        // appears, and it was serving perfectly well before anybody edited it.
        upstreamsAreServing(declared);
        LOG.info("tenant {} is being rebuilt where it stands: {}", code, change.says());
        runtimes.remove(code);
        listener.tenantDown(code);
        authorities.remove(code);
        unmount(code, serving);
        mountTenant(declared);
        redeclared.remove(code);
        // Whoever streams from this tenant was handed its feed when they were
        // wired, and that feed belonged to the runtime that has just been
        // replaced. Re-wiring them is not a courtesy: a dependent left holding
        // the old one reads from a pool nobody owns any more, and says nothing
        // about it because a stream that delivers no events looks exactly like
        // an upstream with nothing to say.
        for (TenantRuntime dependent : runtimes.values()) {
            boolean streamsFromIt = dependent.spec().dependencies().stream()
                    .anyMatch(dependency -> dependency.name().equals(code));
            if (!streamsFromIt) {
                continue;
            }
            javax.sql.DataSource on = tenantDataSources.get(dependent.spec().code());
            if (on == null) {
                continue;
            }
            wireDependencies(dependent.spec(), dependent, on);
            LOG.info("tenant {} was wired again: the tenant it streams from was rebuilt",
                    dependent.spec().code());
        }
    }

    /**
     * How many dependency streams this node keeps in step at once.
     *
     * <p>Separate from how many tenants come up together, and higher, because
     * the two are bounded by different things. A bring-up holds a validator,
     * which is heap; a stream reads a feed, converts payloads and writes
     * copies, which is a database and a core. Bounding streams by the
     * bring-up number meant tuning them for somebody else's constraint — and
     * the bring-up number came down to two for a heap reason that says
     * nothing at all about replication.
     *
     * <p>Bounded rather than unbounded because a node's streams share more
     * than its database. Every one in flight is reading a feed, rebuilding a
     * CodeSystem from its source's concepts, converting it and taking it apart
     * again — and a payload being converted is held whole. Eight was the first
     * answer here and the suite met {@code OutOfMemoryError} under it, which
     * is the same evidence that brought the bring-up bound down: the memory is
     * the bound, and a number chosen for the database alone was choosing on
     * the wrong axis.
     *
     * <p>Four, then, and a deployment that has measured its own streams raises
     * it deliberately — which is what the property is for.
     */
    private volatile int streamsTogether = 4;

    /** How many dependency streams this node may keep in step at once. */
    public void streamsTogether(int atOnce) {
        if (atOnce < 1) {
            throw new IllegalArgumentException("a node that keeps no streams in step at a time "
                    + "keeps none of them in step: " + atOnce);
        }
        this.streamsTogether = atOnce;
    }

    /**
     * How many tenants this node brings up at once.
     *
     * <p>Bounded rather than unbounded, and the bound is small on purpose:
     * each bring-up opens a pool, sets up a schema and — where the face
     * validates — loads a core package that wants heap. Two dozen of those at
     * once is not two dozen times faster; it is a node that dies as an
     * out-of-memory error three frames under a message that mentions none of
     * this.
     *
     * <p><b>Two, not four.</b> Four is what this was written as, and the
     * suite proving it met {@code OutOfMemoryError} on one tenant of eight —
     * on a JVM with rather more heap than a serving node is given. The number
     * that matters is not how many a node can start, it is how many
     * validators it can hold at once, and that is a property of the deployment
     * rather than of this class. So the default is the smallest one that is
     * still not a queue, and a deployment with heap to spare raises it
     * knowing what it is spending.
     */
    private volatile int broughtUpTogether = 2;

    /**
     * The room {@link #broughtUpTogether} describes, shared by every pass.
     *
     * <p>A tenant coming up where nothing of it is served takes a place, for
     * as long as its mount runs. Two things do not: what a bring-up can decide
     * without creating anything, and a serving tenant rebuilt in place. The
     * first holds nothing. The second takes the tenant down before it builds
     * again, so what it holds replaces what the tenant held; the node holds
     * at most what it serves plus this many, as it did when rebuilds queued.
     */
    private volatile java.util.concurrent.Semaphore broughtUpRoom =
            new java.util.concurrent.Semaphore(2);

    /**
     * How many tenants may come up at once here. A deployment whose tenants
     * are slow to provision and whose node has room can raise it; one is the
     * old behaviour, in order, for anybody who wants it back.
     */
    public void broughtUpTogether(int atOnce) {
        if (atOnce < 1) {
            throw new IllegalArgumentException("a node that brings up no tenants at a time "
                    + "serves nothing: " + atOnce);
        }
        this.broughtUpTogether = atOnce;
        this.broughtUpRoom = new java.util.concurrent.Semaphore(atOnce);
    }

    /**
     * Runs the work for each item, several at a time, and returns when every
     * one of them is finished. Each one carries its own failure: work that
     * throws is that item's trouble and nobody else's.
     */
    private <T> void together(java.util.List<T> work, int bound,
            java.util.function.Consumer<T> each) {
        int atOnce = bound;
        if (work.size() <= 1 || atOnce <= 1) {
            work.forEach(each);
            return;
        }
        java.util.concurrent.Semaphore room = new java.util.concurrent.Semaphore(atOnce);
        java.util.List<Thread> running = new java.util.ArrayList<>(work.size());
        for (T one : work) {
            running.add(Thread.ofVirtual().start(() -> {
                room.acquireUninterruptibly();
                try {
                    each.accept(one);
                } catch (Throwable escaped) {
                    // Whatever the work did not catch for itself. A virtual
                    // thread that dies takes its reason with it: join()
                    // returns normally, the scan reports what it served, and
                    // the tenant that did not come up leaves NO log line, no
                    // state and no trouble record — it is simply not there.
                    //
                    // That is worse than any failure it could be reporting,
                    // because there is nothing to search for. So this is the
                    // floor: the work still owns its own failures, and this
                    // catches only what got past them.
                    LOG.error("bring-up died with nothing catching it: work={}", one, escaped);
                } finally {
                    room.release();
                }
            }));
        }
        for (Thread thread : running) {
            try {
                thread.join();
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
                // The scan is being torn down. Nothing is left half-mounted by
                // this: each bring-up rolls itself back or completes.
                return;
            }
        }
    }

    /**
     * What this deployment is declared to serve, right now.
     *
     * <p>The records, once there is a managing tenant to hold them: the sweep
     * then reconciles against what was <b>applied</b> rather than against a
     * listing it takes itself, so absence has a cause somebody produced. A
     * mount that vanished, a half-written file, a ConfigMap between two
     * generations — none of them reach this list, because applying refuses an
     * incomplete read and the records keep saying what they last said.
     *
     * <p>Without a managing tenant there are no records, and reading the
     * source directly is the floor: a deployment cannot bootstrap out of a
     * store it has not built yet, and the managing tenant itself is declared
     * by configuration for the same reason.
     */
    private java.util.List<cloud.jengu.dbo.sync.ConfigApplication.Declared> declaredNow() {
        ObjectStore management = managementCode == null ? null : runStores.get(managementCode);
        if (management == null) {
            return source().fetch().declarations();
        }
        java.util.List<cloud.jengu.dbo.sync.ConfigApplication.Declared> onRecord =
                new java.util.ArrayList<>();
        for (cloud.jengu.dbo.core.api.StoredObject record : management.select(
                cloud.jengu.dbo.core.api.Criteria.of(TenantDeclarationModel.TYPE))) {
            cloud.jengu.dbo.sync.ConfigApplication.Declared declared =
                    new cloud.jengu.dbo.sync.ConfigApplication.Declared(
                            TenantDeclarationModel.TYPE, record.id(), record.payload());
            // Named by the tenant it declares, which is what somebody looking
            // for it would search — and by the record's own id when it cannot
            // be read at all, so it can still be named in a card.
            onRecord.add(codeOf(declared)
                    .map(code -> new cloud.jengu.dbo.sync.ConfigApplication.Declared(
                            TenantDeclarationModel.TYPE, code, record.payload()))
                    .orElse(declared));
        }
        return onRecord;
    }

    /**
     * What this runtime is doing about each tenant it has been told about
     *.
     *
     * <p>Serving, coming up and failed are different facts, and the third is
     * the one an operator most wants: a list that silently omitted a tenant
     * that failed would answer "which tenants are fine" while looking like it
     * answered "which tenants exist".
     *
     * <p>From runtime state, never from re-reading the spec directory. The
     * caller is comparing this answer against that directory, so an answer
     * taken from it agrees by construction and can only ever say "no drift".
     */
    public List<TenantState> tenantStates() {
        List<TenantState> out = new java.util.ArrayList<>();
        states.forEach((code, state) -> out.add(new TenantState(code,
                !runtimes.containsKey(code) ? state
                        : owed.containsKey(code) ? TenantState.State.DEGRADED
                        : TenantState.State.SERVING)));
        out.sort(java.util.Comparator.comparing(TenantState::code));
        return List.copyOf(out);
    }

    /**
     * What this box is now, after whatever just changed.
     *
     * <p>A per-tenant line answers "what happened"; this answers "what is
     * true". An operator reading a log two hours later needs the second one,
     * and reconstructing it by replaying every up and down event is how a
     * count goes wrong.
     */
    private void rollup() {
        // Emitted only when the shape actually changed. A scan loop that
        // restates the same counts every two seconds turns the log into a
        // heartbeat, and a heartbeat is what people filter out — including
        // on the run where the number finally moved.
        String shape = runtimes.keySet().stream().sorted().collect(java.util.stream.Collectors.joining(","));
        if (shape.equals(lastRollup)) {
            return;
        }
        lastRollup = shape;
        // Counted by whatever versions are actually being served: naming two of
        // them here would go quietly wrong the day a third is installed, and a
        // rollup that under-reports is worse than one that says nothing.
        String byVersion = runtimes.values().stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        r -> r.spec().face(), java.util.TreeMap::new,
                        java.util.stream.Collectors.counting()))
                .entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(java.util.stream.Collectors.joining(" "));
        LOG.info("tenants: serving={} {} pdi={}",
                runtimes.size(),
                byVersion.isEmpty() ? "versions=none" : byVersion,
                runtimes.values().stream().filter(r -> r.spec().pdi()).count());
    }

    /**
     * Brings a tenant up, or leaves nothing behind.
     *
     * <p>A bring-up mounts surfaces as it goes, and it can fail after some of
     * them are up — a spec that declares SCIM it cannot serve, a vocabulary
     * that will not publish. What was mounted used to stay mounted, so the
     * retry two seconds later did not meet the original problem: it met its
     * own OIDC context and died as {@code cannot add context to list}. The
     * ledger an operator reads then said that, forever, instead of saying
     * which spec was wrong.
     */
    private void bringUp(TenantSpec spec) {
        try {
            mountTenant(spec);
        } catch (RuntimeException | Error incomplete) {
            // Only what was never published. Everything after publication is
            // owed rather than thrown, so this is the guard, not the path: a
            // tenant somebody may already be talking to is not unmounted.
            if (!runtimes.containsKey(spec.code())) {
                rollBack(spec.code());
            }
            throw incomplete;
        }
    }

    /**
     * Where a tenant keeps the secrets its owner gives it: opened through the
     * deployment's Vault under the tenant's own Transit key, and nothing else,
     * and kept by the tenant's authority.
     */
    private OwnersConfiguration.Secrets secretsOf(String code,
            TenantSpec.Configuration configuration) {
        String key = configuration.key() != null ? configuration.key() : "tenant-" + code;
        return new OwnersConfiguration.Secrets() {

            @Override
            public Map<String, String> open(SopsFile file) {
                VaultTransit transit = vault;
                if (transit == null) {
                    throw new IllegalArgumentException(file.name() + " holds secrets, and "
                            + "this deployment names no Vault to open them through");
                }
                // THE TENANT'S OWN KEY, in the deployment's own engine. A file
                // wrapped under another tenant's key would otherwise have the
                // store open what that tenant's owner sealed.
                SopsFile.VaultRecipient recipient = file.vault().stream()
                        .filter(one -> one.keyName().equals(key)
                                && one.enginePath().equals(transit.mount()))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException(
                                file.name() + " is not wrapped by this tenant's key '" + key
                                        + "' in '" + transit.mount() + "'"));
                return file.open(transit.unwrap(key, recipient.wrapped()));
            }

            @Override
            public void keep(String name, String value) {
                authorityHolding(code, name).keepSecret(name,
                        value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }

            @Override
            public void forget(String name) {
                authorityHolding(code, name).forgetSecret(name);
            }
        };
    }

    /**
     * A secret for a run of a step, where the step declares it: a step
     * reaches what its declaration names and nothing else the tenant holds.
     */
    private java.util.Optional<byte[]> reachSecret(TenantSpec spec,
            cloud.jengu.dbo.policy.PolicyObjectStore engine, cloud.jengu.dbo.work.Run run,
            String by, String name) {
        String step = run.process() + "." + run.step();
        boolean declared = spec.steps().stream().anyMatch(one -> one.code().equals(step)
                && TenantSpec.reaches(one.secrets(), name));
        if (!declared) {
            throw new IllegalStateException(spec.code() + ": step '" + step + "' does not "
                    + "declare the secret '" + name + "', and a step reaches only the secrets "
                    + "it declares");
        }
        cloud.jengu.dbo.auth.TenantAuthority authority = authorities.get(spec.code());
        java.util.Optional<byte[]> reached = authority == null ? java.util.Optional.empty()
                : authority.secret(name);
        if (reached.isPresent()) {
            // WHICH SECRET, BY ITS OWN NAME, on the trail of the run that
            // reached it: a family is what the step may reach, and the
            // account says what it did.
            String outer = cloud.jengu.dbo.core.api.Caller.run();
            cloud.jengu.dbo.core.api.Caller.setRun(run.key());
            try {
                engine.recordCustom("secret", "HeldSecret", name,
                        java.util.Map.of("by", by, "step", step));
            } finally {
                if (outer == null) {
                    cloud.jengu.dbo.core.api.Caller.clearRun();
                } else {
                    cloud.jengu.dbo.core.api.Caller.setRun(outer);
                }
            }
        }
        return reached;
    }

    /**
     * The tenant's people's keys, wrapped under its working key and looked up
     * by the index it kept — and, while the tenant is moving its keys, moved
     * from under the deployment's key here.
     */
    private cloud.jengu.dbo.pdi.PersonVault personVault(String code,
            javax.sql.DataSource dataSource) {
        WorkingKeys.Held held = workingKeys.get(code);
        cloud.jengu.dbo.pdi.PersonVault vault = new cloud.jengu.dbo.pdi.PersonVault(dataSource,
                held.key(), held.index(), held.moving() ? authorityConfig.kek() : null);
        int moved = vault.rewrapAll();
        if (moved > 0) {
            LOG.info("tenant's people's keys moved under its working key: code={} keys={}",
                    code, moved);
        }
        return vault;
    }

    /**
     * What wraps a tenant's working key: the deployment's own key, a Transit
     * key in the deployment's Vault, or one in a Vault the owner runs, reached
     * with this deployment's service account token under the role it grants.
     */
    private KeyWrapper wrapperFor(TenantSpec.WorkingKey declared) {
        if (declared == null) {
            return KeyWrapper.deployment(authorityConfig.kek());
        }
        if (declared.vault() == null) {
            VaultTransit deployments = vault;
            if (deployments == null) {
                throw new IllegalStateException("the working key is wrapped by '"
                        + declared.key() + "' in this deployment's Vault, and it names none");
            }
            return KeyWrapper.transit(deployments.withMount(declared.mount()), declared.key());
        }
        java.net.URI owners = java.net.URI.create(declared.vault());
        return KeyWrapper.transit(new VaultTransit(owners, declared.mount(),
                VaultTransit.kubernetes(owners, declared.authMount() == null ? "jwt"
                        : declared.authMount(), declared.role(), serviceAccountToken)),
                declared.key());
    }

    /**
     * Every serving tenant whose working key is held elsewhere and was last
     * unwrapped longer ago than it is trusted for, asked again; one whose key
     * will not unwrap is taken down, and is not brought up again while it
     * will not.
     */
    private void sealWhatNoLongerUnwraps() {
        java.time.Instant now = java.time.Instant.now();
        for (Map.Entry<String, HeldElsewhere> one : List.copyOf(heldElsewhere.entrySet())) {
            HeldElsewhere held = one.getValue();
            if (held.checked().plus(workingKeyRecheck).isAfter(now)) {
                continue;
            }
            try {
                WorkingKeys.check(held.identities(), held.wrapper());
                heldElsewhere.put(one.getKey(), new HeldElsewhere(held.identities(),
                        held.wrapper(), now));
            } catch (RuntimeException revoked) {
                heldElsewhere.remove(one.getKey());
                LOG.warn("tenant sealed: its working key would not unwrap: code={} reason={}",
                        one.getKey(), revoked.getMessage());
                takeDown(one.getKey(), "its working key would not unwrap: "
                        + revoked.getMessage());
            }
        }
    }

    /**
     * A file of a tenant's secrets, written as SOPS would through the
     * deployment's Vault under the tenant's key, to the recipients the
     * repository's .sops.yaml names at its declared ref.
     */
    private byte[] secretsWritten(TenantSpec spec, String path, Map<String, String> secrets) {
        VaultTransit transit = vault;
        if (transit == null) {
            throw new IllegalArgumentException("this deployment names no Vault to wrap "
                    + spec.code() + "'s secrets through");
        }
        TenantSpec.Configuration configuration = spec.configuration();
        String key = configuration != null && configuration.key() != null
                ? configuration.key() : "tenant-" + spec.code();
        String sopsYaml = null;
        if (configuration != null) {
            try (ConfigRepository repository = ConfigRepository.stored(
                    tenantDataSources.get(spec.code()), spec.code())) {
                sopsYaml = repository.read(repository.resolve(configuration.ref()), ".sops.yaml")
                        .map(bytes -> new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
                        .orElse(null);
            }
        }
        return new SopsWriter(transit, key).write(path, secrets, sopsYaml);
    }

    /** What a step's search asks, parameter by parameter, as the face narrows by them. */
    private static Map<String, String> asked(String tenant, TenantSpec.Step step) {
        TenantSpec.Starts starts = step.starts();
        String search = starts.change() != null ? starts.change() : starts.due();
        Map<String, String> params = new java.util.LinkedHashMap<>();
        int query = search.indexOf('?');
        if (query >= 0 && query < search.length() - 1) {
            for (String pair : search.substring(query + 1).split("&")) {
                int equals = pair.indexOf('=');
                if (equals <= 0) {
                    throw new IllegalArgumentException(tenant + ": step '" + step.code()
                            + "' starts on a search over " + starts.type()
                            + " with a parameter that names no value");
                }
                params.put(java.net.URLDecoder.decode(pair.substring(0, equals),
                                java.nio.charset.StandardCharsets.UTF_8),
                        java.net.URLDecoder.decode(pair.substring(equals + 1),
                                java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return params;
    }

    /**
     * Every search a step of the tenant starts on, compiled by its face before
     * the tenant comes up, and refused by name where it cannot be asked.
     *
     * <p><b>Two ways a watch would otherwise match nothing, saying nothing.</b>
     * A search the face cannot compile was dropped where it was matched; and
     * behind the membrane, a search naming what identifies a person is asked
     * of a record that no longer holds it, so it finds nobody. Both are the
     * declaration's mistake and are said to its author, naming the parameter
     * or the element — never a value, which may itself identify somebody.
     */
    private void refuseWhatItsStepsCannotWatch(TenantSpec spec, FhirStoreFacade store) {
        cloud.jengu.dbo.pdi.PdiSpec membrane = spec.pdi() ? cloud.jengu.dbo.pdi.PdiSpec.fhir()
                : null;
        for (TenantSpec.Step step : spec.steps()) {
            TenantSpec.Starts starts = step.starts();
            String search = starts == null ? null
                    : starts.change() != null ? starts.change() : starts.due();
            if (search == null) {
                continue;
            }
            String type = starts.type();
            Map<String, String> params = asked(spec.code(), step);
            cloud.jengu.dbo.core.api.Criteria criteria;
            try {
                criteria = store.narrow(type, params);
            } catch (RuntimeException cannot) {
                throw new IllegalArgumentException(spec.code() + ": step '" + step.code()
                        + "' starts on a search over " + type + " by " + params.keySet()
                        + " that its face cannot ask: " + cannot.getClass().getSimpleName(),
                        cannot);
            }
            if (membrane == null || !membrane.isPersonType(type)) {
                continue;
            }
            for (String path : criteria.matchedPaths()) {
                String element = membrane.identifyingElementFor(type, path);
                if (element != null) {
                    throw new IllegalArgumentException(spec.code() + ": step '" + step.code()
                            + "' starts on a search over " + type + " by its " + element
                            + ", which identifies somebody and is sealed behind the membrane: "
                            + "a search on it would find nobody, ever. Start on a change to "
                            + type + " itself, or on an element that does not identify");
                }
            }
        }
    }

    private cloud.jengu.dbo.auth.TenantAuthority authorityHolding(String code, String secret) {
        cloud.jengu.dbo.auth.TenantAuthority authority = authorities.get(code);
        if (authority == null) {
            throw new IllegalArgumentException("'" + secret + "' is a secret, and " + code
                    + " has no authority to keep it");
        }
        return authority;
    }

    /**
     * Everything a bring-up mounted, taken back down — with or without a
     * runtime, because a bring-up can fail on either side of the moment one
     * exists. Not a retraction: nothing served, nobody was told, and there is
     * nothing to record.
     */
    private void rollBack(String code) {
        TenantRuntime staged = mounting.remove(code);
        authorities.remove(code);
        unmount(code, staged);
    }

    /**
     * Every tenant this one is brought up from, serving — asked before anything
     * is created, or the bring-up waits.
     *
     * <p>All of them, here, and not each where it is first needed. The declared
     * upstream was asked here; the projection a zone is read through was asked
     * at wiring and the zone behind a member's identity hub when the hub was
     * built — both after the database, the authority and every surface were up
     * — so a tenant arriving before them went most of the way up, was rolled
     * back, and did it again on every scan until they came. A wait has nothing
     * to undo when it is decided before there is anything.
     *
     * <p>Serving means published: an upstream is in the runtimes only once its
     * own bring-up has finished, so a face root still taking its face is not
     * one anybody can stream from yet.
     */
    private void upstreamsAreServing(TenantSpec spec) {
        if (places.contains(spec.code())) {
            // A place's upstreams are its origin's, and run there: what it
            // takes from them arrives already composed, on the origin's feed.
            // All but the face root, which a site runs beside its places so
            // that the face is not carried across the link.
            TenantSpec.Dependency face = faceChainOf(spec);
            if (face != null && !runtimes.containsKey(face.name())) {
                throw new UpstreamNotReady(spec.code(), face.name());
            }
            return;
        }
        for (TenantSpec.Dependency dependency : spec.dependencies()) {
            // The declared upstream, which has to be up whichever way this
            // tenant ends up reading it: a projection of a zone is brought up
            // from that zone, so the zone comes first either way.
            TenantRuntime named = runtimes.get(dependency.name());
            if (named == null) {
                throw new UpstreamNotReady(spec.code(), dependency.name());
            }
            // And the projection standing between them, where the zone is
            // written in another face: that is the tenant actually read.
            String from = ZoneProjections.servedBy(spec, dependency, named.spec().face());
            if (!runtimes.containsKey(from)) {
                throw new UpstreamNotReady(spec.code(), from);
            }
        }
        // The zone a member federates through: its hub is built from the
        // zone's own records and authority.
        if (authorityConfig != null && spec.zone() != null
                && !zoneHubs.containsKey(spec.zone()) && !runtimes.containsKey(spec.zone())) {
            throw new UpstreamNotReady(spec.code(), spec.zone());
        }
    }

    /**
     * Everything a bring-up can decide from the declaration and the runtimes
     * already serving, decided before anything is created — and before the
     * bring-up takes its place in the room.
     *
     * <p><b>Outside the room, because none of it holds what the room
     * bounds.</b> The room counts validators, and these hold none: a lookup
     * in the face registry, a comparison against what the face declares, a
     * look at which tenants are up. Asked inside it, a declaration naming a
     * face nothing provides waited behind every bring-up that did hold one —
     * minutes each, on a node bringing up several — and was reported coming
     * up for all of that time, when its answer was known the moment it was
     * read. A tenant waiting for an upstream likewise took a place it could
     * not use while the upstream it waited for queued behind it.
     *
     * @return the face that will serve it
     */
    private FhirVersion decidedBeforeAnythingIsHeld(TenantSpec spec) {
        // Dependencies wire against the upstream's LIVE runtime —
        // like the zone hub, an upstream that isn't up yet stops bring-up
        // here, before anything is created, and the scan retries once it is.
        // The same exception the wiring itself throws: a dependent met before
        // its upstream is COMING_UP rather than FAILED, which is the
        // difference between a wait and a fault on the operator's card.
        upstreamsAreServing(spec);
        theZoneItNamesSaysItIsOne(spec);
        // Resolved before anything is created. A tenant declaring a version
        // nothing provides is refused because nothing provides it, and asking
        // first means the refusal leaves no database behind to clean up.
        FhirVersion version = versions.require(spec.face());
        // The refusing half of the face contract: what this spec
        // requires, compared against what the face declares, before the
        // database exists. An absent capability used to surface where it was
        // first needed — mid-request, or as a quiet degradation.
        FaceRequirements.refuseUnservable(spec, version.face());
        return version;
    }

    /**
     * Brings one tenant up as one span under the tenant, every line logged on
     * the way naming it; a bring-up that throws ends its span as failed.
     */
    private void mountTenant(TenantSpec spec) {
        BringUpStages stages = new BringUpStages(spec.code(), telemetry());
        try (cloud.jengu.dbo.runner.TenantLogContext ignored =
                cloud.jengu.dbo.runner.TenantLogContext.of(spec.code(), null)) {
            mountTenant(spec, stages);
            stages.said();
        } catch (RuntimeException | Error thrown) {
            stages.failed();
            throw thrown;
        }
    }

    private volatile cloud.jengu.dbo.telemetry.Telemetry telemetry;

    private cloud.jengu.dbo.telemetry.Telemetry telemetry() {
        cloud.jengu.dbo.telemetry.Telemetry found = telemetry;
        if (found == null) {
            found = cloud.jengu.dbo.telemetry.Telemetry.installed();
            telemetry = found;
        }
        return found;
    }

    private void mountTenant(TenantSpec spec, BringUpStages stages) {
        // Asked again here, inside the room: an upstream can go between the
        // look before the room and the moment there is room.
        FhirVersion version = decidedBeforeAnythingIsHeld(spec);
        stages.reached("decided");
        TenantDatabaseProvisioner.TenantDatabase db = provisioner.provision(spec);
        stages.reached("provisioned");
        tenantDataSources.put(spec.code(), db.dataSource());
        String base = baseUrl(spec.code());
        cloud.jengu.dbo.rest.RequestAuthenticator guard = null;
        cloud.jengu.dbo.auth.TenantAuthority tenantAuthority = null;
        if (authorityConfig != null) {
            String issuerBase = authorityConfig.issuerBase() != null
                    ? authorityConfig.issuerBase()
                    : "http://" + host + ":" + port();
            String oidcPath = "/t/" + spec.code() + "/oidc";
            PgObjectStore identities = new PgObjectStore(db.dataSource(),
                    cloud.jengu.dbo.auth.IdentityModel.registrations());
            // THE WORKING KEY FIRST: everything the authority keeps secret is
            // wrapped under it, and a tenant whose key will not unwrap does
            // not come up.
            KeyWrapper wrapper = wrapperFor(spec.workingKey());
            WorkingKeys.Held held = WorkingKeys.resolve(identities, wrapper, spec.workingKey(),
                    authorityConfig.kek(), this::wrapperFor);
            stages.reached("working key resolved");
            workingKeys.put(spec.code(), held);
            cloud.jengu.dbo.auth.TenantAuthority authority = tenantAuthority = new cloud.jengu.dbo.auth.TenantAuthority(
                    identities,
                    issuerBase + oidcPath,
                    new cloud.jengu.dbo.auth.KeyProtector(held.key(),
                            held.moving() ? authorityConfig.kek() : null));
            authority.ensureSigningKey();
            stages.reached("signing key");
            int moved = authority.rewrapKeys();
            stages.reached("keys rewrapped");
            if (moved > 0) {
                LOG.info("tenant keys moved under its working key: code={} keys={}",
                        spec.code(), moved);
            }
            if (wrapper.heldElsewhere()) {
                heldElsewhere.put(spec.code(), new HeldElsewhere(identities, wrapper,
                        java.time.Instant.now()));
            }
            // A place signs its people in with the PIN they set at the tenant,
            // whose verifier it was handed: its link to the tenant may be down
            // when somebody needs to sign in. Nowhere else does a PIN sign
            // anybody in.
            if (places.contains(spec.code())) {
                authority.signsInWith(java.util.Set.of("pin"));
            }
            // A place federates through no zone: the zone's ceremony runs
            // where the zone does, and a site holding its tenant offline has
            // no way to it.
            cloud.jengu.dbo.auth.IdentityHub hub = spec.zone() != null
                    && !places.contains(spec.code()) ? zoneHub(spec) : identityHub;
            if (hub != null) {
                // The hub's default named rather than left for the hub to
                // pick, so a sign-in page has a broker to put on its button.
                authority.federation(new cloud.jengu.dbo.auth.TenantAuthority.Federation(
                        hub.issuer() + "/authorize", hub::assertionKey, hub.issuer(),
                        spec.broker() != null ? spec.broker() : hub.defaultBroker(),
                        spec.acceptedBrokers()));
            }
            if (db.bootstrapClientSecret() != null) {
                // The deployment's own credential for this tenant, and the
                // participation scope is part of that: a host holding
                // a lane over HTTP is the tenant saying so, which is exactly
                // what this credential already is. It grants strictly less
                // than the system scopes beside it — a lane is twelve verbs,
                // and system/*.write is the store. Narrower participation
                // credentials — work/<step>, bounded at issue — are minted
                // per participant by whoever operates the fleet.
                // Erasure is granted EXPLICITLY here, and that is the whole
                // point of it being its own scope: the deployment's own
                // credential may destroy a person's key, and the broad write
                // grant sitting beside it does not imply that. A credential
                // that could write every type still cannot erase anybody
                // unless somebody wrote the word down.
                authority.ensureClient("tenant-bootstrap", db.bootstrapClientSecret(),
                        java.util.List.of("system/*.read", "system/*.write",
                                cloud.jengu.dbo.auth.Scopes.WORK,
                                cloud.jengu.dbo.auth.Scopes.ERASURE,
                                // Identification, granted explicitly for the
                                // same reason erasure is and never as a
                                // consequence of it. They are opposite acts on
                                // one person: this attaches an identity, that
                                // destroys the key that made one legible.
                                cloud.jengu.dbo.auth.Scopes.IDENTITY,
                                // And the fleet: a deployment that operates
                                // the participants may ask what is behind
                                // them. Named here like the rest rather than
                                // implied by the participation scope, which
                                // covers what a worker does and not what
                                // anybody may ask about every worker.
                                cloud.jengu.dbo.auth.Scopes.FLEET));
            }
            if (db.rpClientSecret() != null) {
                // The relying party's record is ensured FROM custody — id,
                // secret and redirect URIs all — so the Secret and the record
                // cannot drift. Which application it is, the store never knows.
                authority.ensureClient(db.rpClientIdOrDefault(), db.rpClientSecret(),
                        java.util.List.of("user/*.read", "user/*.write"),
                        "confidential", db.rpRedirectUris());
            }
            authority.claims(spec.code(), () -> userClaims.get(), claimsMaxBytes);
            authority.sessions(new SignIns(spec.code(), () -> runStores.get(spec.code())));
            sharedServer.createContext(oidcPath, new cloud.jengu.dbo.auth.AuthorityHandler(
                    authority, oidcPath, spec.code(), () -> loginPage.get()));
            authorityContexts.put(spec.code(), oidcPath);
            guard = new cloud.jengu.dbo.auth.AuthorityAuthenticator(authority);
        }
        final cloud.jengu.dbo.auth.TenantAuthority authority = tenantAuthority;
        if (authority != null) {
            authorities.put(spec.code(), authority);
        }
        stages.reached("authority");
        // Built once and shared by everything this bring-up wires. It used to
        // be built twice — the maintenance surface constructed a second one —
        // which is how a tenant came to cost two of the heaviest object here.
        // The face's own vocabulary is served BY the tenant, so the types
        // that carry it are registered whether or not the tenant listed them:
        // a client meeting urn:dbo:run:performer must be able to fetch what
        // defines it, and "the tenant did not ask for CodeSystem" is not an
        // answer a consumer can act on.
        FhirVersion.ForTypes declared = version.forTypes(withVocabularyTypes(spec.types(),
                version.face()));
        stages.reached("face");
        // Checked here rather than trusted, because a misplaced type fails
        // nowhere: its rows are written, read and fed back exactly as they
        // would be from the right domain, and what breaks is a face cut from a
        // schema missing a profile — or carrying a patient — long after the
        // image was handed out.
        cloud.jengu.dbo.fhir.common.FaceDefinitions.refuseIfMisplaced(
                declared.registrations(), version.domain());
        cloud.jengu.dbo.policy.PolicyObjectStore engine =
                policyWrapped(spec, db, declared.registrations(), version.domain(),
                        version.face());
        if (authority != null) {
            authority.attachSubjects(engine); // §16.1: subjects are the tenant's records
        }
        stages.reached("engine");
        // With the tenant's database: a face that validates against current
        // data — the tenant's terminology, and in time its own structure
        // definitions — needs to know where that data lives.
        // Bring-up says what it cost, in the plain log. A first boot on a
        // fresh database does work a later one does not — importing the
        // terminology baseline, publishing the face's vocabulary, reading the
        // tenant's profiles — and the budget test measures the SECOND boot on
        // purpose, so none of this was visible in a number anybody read. It
        // stopped being invisible the day it quadrupled under memory pressure
        // and surfaced as a closed connection pool.
        long facadeAt = System.currentTimeMillis();
        boolean versionHeldAsRecords = spec.faceRoot()
                || spec.dependencies().stream().anyMatch(TenantSpec.Dependency::face);
        // A face with no version behind it has no rows for the index to be
        // built from, so the declaration cannot mean anything there — and a
        // face that read an empty index would refuse nothing at all.
        boolean indexFace = spec.indexFace() && versionHeldAsRecords;
        FhirStoreFacade store = declared.store(engine, base, db.dataSource(),
                versionHeldAsRecords, indexFace);
        long facadeMillis = System.currentTimeMillis() - facadeAt;
        stages.reached("facade");

        // REQ-DBO-TERM-EVERY-TENANT-ANSWERS: the native form is per tenant,
        // so the facade is built here rather than shared — a tenant answers
        // $expand from its own concepts or it is a second-class reader.
        FhirTerminology terminology = declared.terminology(engine, db.dataSource());
        // Subscription dispatching, where the face serves it. The engine was
        // complete, tested and constructed by nothing: a tenant could hold a
        // Subscription, the store would accept it, and no deployment ever
        // called start. This is that call.
        //
        // What the face hands back is something to close, not the engine —
        // the dispatcher is FHIR-blind and its FHIR-shaped halves live in the
        // personality, so the composition root starts it and stops it and
        // knows nothing else about it.
        // Whether this tenant keeps records in its face's record domain is
        // ASKED, not inferred from the spec's shape. Inferring it is what put
        // this defect here: `faceRoot || a face dependency` looked like the
        // answer and was not, because a tenant holding only definitional types
        // keeps them in the definitions domain whatever kind it is — which is
        // true of a zone, and a zone is neither of those things.
        //
        // The rest are resolved the same way, and for the same reason: whether
        // a tenant has an authority follows from how the deployment is
        // configured, whether it has a vault from whether one was built, and
        // which type holds identities from what was declared. Each used to be
        // re-derived at the site that needed it.
        TenantFacts facts = PublishedFacts.of(spec, new TenantFacts.Resolved(
                holdsRecordsInFaceDomain(declared.registrations(), version.domain()),
                authority != null,
                vaults.get(spec.code()) != null,
                identityTypeOf(spec) != null),
                // FROM THE SPEC IN HAND, not from the serving runtime: this runs
                // during bring-up, and the runtime whose declines would be
                // read is the one being built.
                !fleetStepCodes.isEmpty() && !spec.declines().containsAll(fleetStepCodes)
                        // Or its jurisdictions': an exchange a zone offers it is
                        // asked for at its own door, and a member declaring no
                        // steps of its own would otherwise have none to ask at.
                        || !zones.exchangeSteps(spec.code()).isEmpty());
        // A SEARCH IT CANNOT ASK IS REFUSED NOW, while the declaration is in
        // hand: once the feed is read it would only match nothing, for ever.
        refuseWhatItsStepsCannotWatch(spec, store);
        // What its steps that start on a change watch, known before its feed
        // is first read; handed to those steps once they stand, at surfaces.
        StepWatches watching = new StepWatches(selfStartingSteps(spec),
                places.contains(spec.code()));
        if (selfStartingSteps(spec).stream().allMatch(step -> step.starts() == null)) {
            watching.detached();
        }
        watches.put(spec.code(), watching);
        java.util.List<AutoCloseable> leftBehind = new java.util.ArrayList<>(
                activities.runAt(TenantPoint.DISPATCH,
                        new TenantActivities.Provisioned(facts, db.dataSource(), store,
                                version.domain()),
                        (name, failed) -> LOG.warn("tenant {}: activity {} failed at {}",
                                spec.code(), name, TenantPoint.DISPATCH.spelling(), failed)));
        // The tenant's feeds exist from here, so this is where anybody
        // watching one starts reading it.
        leftBehind.addAll(observations.startFor(facts, version.domain(),
                (watched, domain) -> new PgChangeFeed(db.dataSource(), domain),
                (name, failed) -> LOG.warn("tenant {}: observer {} failed",
                        spec.code(), name, failed)));
        activityCloseables.put(spec.code(), leftBehind);
        publishedFacts.put(spec.code(), facts);
        reached(TenantPoint.DISPATCH, facts);
        // The lane's own objects, built once for this tenant and shared by
        // everything that reaches for a lane.
        //
        // The WORK domain's feed, not the tenant's content feed: runs and
        // declarations are work-domain records, and a lane reading the
        // content feed polls a stream runs never appear in — which looks
        // exactly like a lane with no work, for ever.
        cloud.jengu.dbo.core.api.feed.ChangeFeed laneFeed =
                new PgChangeFeed(db.dataSource(), cloud.jengu.dbo.work.WorkModel.DOMAIN);
        // WITH the step catalogue, and that is load-bearing rather than
        // tidy. Reports land through the actions a step declares
        // (REQ-DBO-PROC-REPORT-THROUGH-DECLARED-ACTIONS), the rule lives at
        // the primitive so every door meets one copy of it — and a Runs built
        // without a catalogue resolves no declaration and therefore narrows
        // nothing. Built without one, this lane accepted a close from a step
        // whose declaration says its closure is a person's act, and the rule
        // was enforced only where a caller happened to pass a catalogue: a
        // test, which builds whatever it needs. Composed rather than
        // installed-only, so a participant's introduced step is held to the
        // declaration it introduced, exactly as the authoring surface is.
        // Who is told when one of this tenant's runs becomes claimable. One
        // object, because the store's end and the listeners' end have to be
        // the same one: a deployment that built two would have a store telling
        // nobody and a door listening to nothing, and neither half would look
        // wrong on its own.
        //
        // Nothing may be listening, and that is the ordinary case — then this
        // costs a reference comparison per run and the takers poll as they
        // always did.
        cloud.jengu.dbo.runner.InProcessWakeups claimable =
                new cloud.jengu.dbo.runner.InProcessWakeups();
        wakeups.put(spec.code(), claimable);
        cloud.jengu.dbo.work.Runs laneRuns = new cloud.jengu.dbo.work.Runs(
                runStores.get(spec.code()),
                new cloud.jengu.dbo.work.Introductions(runStores.get(spec.code()), steps)
                        .composedWith(),
                claimable);
        // Built here rather than beside the door it used to be built beside.
        // A lane needs no authority — an authority answers "who is asking",
        // which is a question the framework's own registry never poses — so
        // gating the lane on one gave a tenant without a door no lane at all,
        // including for the bundle sitting next to it in the container.
        cloud.jengu.dbo.sync.Lanes replication = new cloud.jengu.dbo.sync.Lanes(
                runStores.get(spec.code()), laneFeed, laneRuns, spec.code(),
                // The trail replicates through the audit refusal's one
                // admission; the engine below the policy wrapper is
                // what everything else on this lane writes through.
                engine instanceof cloud.jengu.dbo.core.api.AuditReplay admitted ? admitted : null,
                // The second bound: declarations by type, from the tenant's
                // content feeds. What the lane admits by type is every type
                // the tenant declared except the ones about a person — those
                // travel by work or not at all. Both feeds, because a declared
                // set spans them: a profile or a value set a tenant authors is
                // on the one its face moves on, and an observation is not.
                new PgChangeFeed(db.dataSource(), version.domain()),
                new PgChangeFeed(db.dataSource(), cloud.jengu.dbo.core.api.Domains.DEFINITIONS),
                declarationTypes(spec));
        // WHICH PLACE MADE IT, kept where every other copy's source is kept:
        // a record a place's run produced is read here with the place it came
        // from as its source, as a record a dependency streamed is read with
        // the dependency.
        java.util.Map<String, String> domainOf = new java.util.HashMap<>();
        declared.registrations().forEach(registration ->
                domainOf.put(registration.typeName(), registration.domain()));
        replication.recordingWhence((item, from) -> {
            String domain = domainOf.get(item.typeName());
            if (domain != null) {
                PlaceOrigins.note(db.dataSource(), domain, item.id(), from, item.typeName(),
                        item.version());
            }
        });
        // BY WHAT THINGS ARE, across stores: a place's record comes home
        // naming others as questions, answered here as the configuration's
        // are, by the same face.
        replication.namingAcrossStores(store.references().orElse(null));
        // Sealed where there is a vault to seal with. A tenant behind the
        // membrane holds its people's keys, and content named for one of them
        // is kept under that key — so erasing the person destroys the
        // recording, rather than leaving it readable beside a receipt that says
        // otherwise. The same store a place hands its runs' content home from,
        // and the tenant keeps what arrives in.
        cloud.jengu.dbo.core.api.BlobStore content = blobsFor(spec,
                new cloud.jengu.dbo.postgres.PgBlobStore(db.dataSource()), engine);
        replication.carryingContent(content);
        // What a place handed home and this tenant did not take is on the
        // tenant's trail as the place's, under the run that produced it —
        // through the contributed-event path, so actor and time are the
        // machinery's. What happened is the code, and the record is the one
        // a reader here can follow: the tenant's own where the write stayed
        // on the place, and the place's where it was refused.
        replication.sayingWhatItDidNotTake((from, item, run, outcome, holds) -> {
            java.util.Map<String, String> detail = new java.util.LinkedHashMap<>();
            detail.put("place", from);
            detail.put("outcome", outcome);
            if (holds != null) {
                detail.put("holds", holds);
            }
            String outer = cloud.jengu.dbo.core.api.Caller.run();
            if (run != null) {
                cloud.jengu.dbo.core.api.Caller.setRun(run);
            }
            try {
                // ONCE per place, record and version: a place hands a run's
                // work again while the run's own feed keeps moving, and what
                // was not taken is the same answer every time it arrives.
                String about = holds != null ? holds : item.typeName() + "/" + item.id();
                engine.recordCustom("write-back." + outcome,
                        about.substring(0, about.indexOf('/')),
                        about.substring(about.indexOf('/') + 1), detail, null,
                        "write-back " + from + " " + item.typeName() + "/" + item.id() + "/"
                                + item.version());
            } finally {
                if (outer == null) {
                    cloud.jengu.dbo.core.api.Caller.clearRun();
                } else {
                    cloud.jengu.dbo.core.api.Caller.setRun(outer);
                }
            }
        });
        TenantRuntime runtime = new TenantRuntime(spec, engine, store,
                new PgChangeFeed(db.dataSource(), version.domain()),
                new PgChangeFeed(db.dataSource(), cloud.jengu.dbo.core.api.Domains.DEFINITIONS),
                withAuditSurface(withPolicyNote(new FhirHttpServer(sharedServer, store,
                        terminology, "/t/" + spec.code() + "/fhir", guard,
                        // What this deployment is reached from, which the
                        // socket cannot say when a host holds the web tier
                        // and says the wrong thing when it is bound to
                        // 0.0.0.0. Every Location this surface writes and the
                        // capability statement's own URL come from here.
                        base), spec),
                        version.face(), engine),
                terminology, replication, content,
                // Null where the tenant has none, which is the whole of what
                // a host is told about a tenant nobody can sign in to.
                tenantAuthority);
        // Staged, not published: what is mounted has to be reachable so a
        // bring-up that throws can be taken back down, and a runtime here is
        // nobody's upstream — a dependent that resolved one mid-wire would
        // call feed() on a tenant whose own streams do not exist yet.
        mounting.put(spec.code(), runtime);
        stages.reached("mounted");
        // Applying what somebody declares for this tenant, and — where this is
        // the tenant that holds them — asking the deployment to apply the
        // declarations it reads itself. Behind the authority like every other
        // private surface: a tenant with none has no way to say who is asking.
        // Never at a place: the repository its declaration names is the
        // origin's, on the origin's disk, and applying it is the origin's.
        if (spec.configuration() != null && !places.contains(spec.code())) {
            // Applied as the face applies a posted set: through its grain, its
            // equivalence and its references. One apply at a time per tenant,
            // because each reads the account the last one left.
            Object oneAtATime = new Object();
            owners.put(spec.code(), (ref, by, preview) -> {
                synchronized (oneAtATime) {
                    // Read now, not at mount: a hot change to where the
                    // configuration is kept replaces the declaration in place.
                    TenantRuntime now = runtimes.getOrDefault(spec.code(), runtime);
                    TenantSpec.Configuration configuration = now.spec().configuration() != null
                            ? now.spec().configuration() : spec.configuration();
                    return new OwnersConfiguration(spec.code(), configuration,
                            () -> ConfigRepository.stored(db.dataSource(), spec.code()),
                            runStores.get(spec.code()),
                            new cloud.jengu.dbo.work.Runs(runStores.get(spec.code())),
                            new cloud.jengu.dbo.sync.ConfigApplication(
                                    runStores.get(spec.code()),
                                    new cloud.jengu.dbo.work.Runs(runStores.get(spec.code())),
                                    version.domain(),
                                    runtime.grain(),
                                    version.face().capability(
                                            cloud.jengu.dbo.core.face.DocumentEquivalence.class)
                                            .orElse(null),
                                    store.references().orElse(null)),
                            secretsOf(spec.code(), configuration))
                            .apply(ref, by, preview);
                }
            });
        }
        if (authority != null) {
            String configurationPath = "/t/" + spec.code() + "/configuration";
            ConfigurationHandler configuring;
            sharedServer.createContext(configurationPath, configuring = new ConfigurationHandler(authority,
                    () -> spec.code().equals(managementCode) ? applyDeclarations() : null,
                    // Applied through the face, not onto the engine alone. A
                    // vocabulary handed over here has to land at the grain
                    // $lookup answers from, and a declaration identical to the
                    // one on record is a read: both are the face's answers to
                    // give, and the engine is type-blind by design.
                    (correlation, declarations) -> new cloud.jengu.dbo.sync.ConfigApplication(
                            runStores.get(spec.code()),
                            new cloud.jengu.dbo.work.Runs(runStores.get(spec.code())),
                            version.domain(),
                            runtime.grain(),
                            version.face().capability(
                                    cloud.jengu.dbo.core.face.DocumentEquivalence.class)
                                    .orElse(null),
                            // And how this face answers a reference that is a
                            // question, so a declaration may name its referent
                            // the way an authored write may.
                            store.references().orElse(null))
                            .apply(spec.code(), correlation, declarations),
                    // A posted read is a source. Nothing here reads anything —
                    // the declarations arrived in the body — and that is the
                    // whole of the difference: a source is what it says about
                    // the set, not where the bytes came from.
                    fetch -> new cloud.jengu.dbo.sync.ConfigApplication(
                            runStores.get(spec.code()),
                            new cloud.jengu.dbo.work.Runs(runStores.get(spec.code())),
                            version.domain(),
                            runtime.grain(),
                            version.face().capability(
                                    cloud.jengu.dbo.core.face.DocumentEquivalence.class)
                                    .orElse(null),
                            // And how this face answers a reference that is a
                            // question, so a declaration may name its referent
                            // the way an authored write may.
                            store.references().orElse(null))
                            .applyFrom(spec.code(), () -> fetch),
                    // Decided per request, not at mount: which tenant manages
                    // the deployment is not known when its context is created,
                    // so a choice made here would be made on an unset field —
                    // the same reason the supplier above defers it.
                    //
                    // Null where this is not that tenant: one that does not
                    // carry the declarations has nothing to compare a proposal
                    // against, and answering anyway would be answering about
                    // somebody else's tenants.
                    declarations -> spec.code().equals(managementCode)
                            ? classify(declarations) : null,
                    owners.get(spec.code())));
            configuring.secretsWriter((path, secrets) -> secretsWritten(spec, path, secrets));
            configurationContexts.put(spec.code(), configurationPath);
        }
        // The maintenance surface, when the tenant has an authority to guard
        // it: backups are system-plane, and a tenant with no authority has no
        // way to say who is asking.
        if (authority != null) {
            String adminPath = "/t/" + spec.code() + "/admin";
            sharedServer.createContext(adminPath, new MaintenanceHandler(authority,
                    db.dataSource(), version.domain(),
                    declared.registrations(),
                    declared.portableRendering(),
                    adminPath,
                    new AuditedImportLedger(
                            (cloud.jengu.dbo.policy.PolicyObjectStore) runtime.engine()),
                    // a reshape writes through the tenant's own engine, so it
                    // is audited, policy-guarded and re-stamped exactly like
                    // any other write
                    runtime.engine(), runtime.store(), runtime.grain(),
                    version.face().capability(
                            cloud.jengu.dbo.core.face.DocumentEquivalence.class)
                            .orElse(null)));
            maintenanceContexts.put(spec.code(), adminPath);
            // The erasure door, the blob door and the identification door
            // stood here, each behind an `if` of its own. They are registered
            // activities now, with those same conditions said out loud as
            // selectors, and they run at the surfaces point below.
            // The participation surface: where a host that is NOT the
            // container obtains a lane. A worker running dbo in-JVM builds
            // its own over its own store and never comes here; a cloud, whose
            // dbo is a separate deployment precisely so the application holds
            // no CREATE DATABASE, has no Runs to build one from and is at the
            // same time the side that serves work. So the lane is mounted
            // beside the tenant's other private surfaces, and what it offers
            // is the twelve verbs and nothing wider — the surface moves, the
            // primitive does not.
            //
            // Guarded by the authority for the same reason maintenance is: a
            // lane acts on the tenant's work, and a tenant with no authority
            // has no way to say who is asking.
            String workPath = "/t/" + spec.code() + "/work";
            // The runs and the work feed come from the bring-up above, not
            // from a second construction here: these are the same objects the
            // tenant's own bookkeeping uses, and a lane is a view onto them
            // rather than a second copy of them.
            cloud.jengu.dbo.work.Declarations laneDeclarations =
                    new cloud.jengu.dbo.work.Declarations(runtime.engine(), laneFeed,
                            DECLARATION_PATIENCE);
            cloud.jengu.dbo.work.Introductions laneIntroductions =
                    new cloud.jengu.dbo.work.Introductions(runtime.engine(), steps);
            // Which participants sit behind which, for sealing past a router.
            // Built once beside the declarations, over the same engine: an
            // edge is one of this tenant's records, and a second Trackables
            // would be a second view of the same edges.
            cloud.jengu.dbo.work.Trackables laneTrackables =
                    new cloud.jengu.dbo.work.Trackables(runtime.engine());
            // The lane built per asker, the same behind every door: the
            // participant is its feed cursor and the identity is what
            // claims, both from the request; the entitlement is from the
            // credential and never from the request.
            // Where a step's result becomes this tenant's records: through
            // the same face a posted transaction bundle goes through, and
            // only for the types each step declared it writes.
            final String answering = spec.code();
            RunResults runResults = new RunResults(spec.code(), spec.steps(), store,
                    step -> zones.exchangeStep(answering, step)
                            .map(TenantSpec.Step::writes).orElse(Set.of()),
                    () -> starters.get(answering));
            cloud.jengu.dbo.runner.transport.Lanes laneFactory =
                    (participant, identity, entitlement) -> {
                        // WHOSE KEYS the asker's own are: the credential the
                        // door verified, which the verb service has made the
                        // caller before asking for this lane. Not the
                        // executor's name — a worker on the stream records
                        // runs under a name of its own while its keys are
                        // its enrolment's — and not the participant named in
                        // the body, which over HTTP is only a cursor's name.
                        // The fleet's lane has no door, and makes its
                        // performer the caller before asking.
                        String asker = cloud.jengu.dbo.core.api.Caller.current();
                        // Heard by this node, whichever door the asker came
                        // through: what a worker asks for is how the node
                        // knows it is there.
                        return new ContactLane(cloud.jengu.dbo.runner.Lane.inProcess(
                                    spec.code(), laneRuns,
                                    laneFeed, laneDeclarations, participant, identity,
                                    runtime.engine(), laneIntroductions, entitlement,
                                    laneTrackables,
                                    // A hop is a travel entry about the TASK,
                                    // through the same contributed-event path
                                    // an application uses — actor and time
                                    // stamped by the machinery, never by the
                                    // lane.
                                    new cloud.jengu.dbo.runner.Lane.Trail() {
                                        @Override
                                        public void handedTo(cloud.jengu.dbo.work.Run run,
                                                String to, cloud.jengu.dbo.work.RunChain.Link link) {
                                            underRun(run, () -> engine.recordCustom("travel",
                                                    cloud.jengu.dbo.work.WorkModel.TYPE, run.id(),
                                                    java.util.Map.of("to", to, "key", run.key(),
                                                            "previous", link.previous(),
                                                            "link", link.link())));
                                        }

                                        // The chain as the trail holds it:
                                        // every travel and access entry of
                                        // the run, each carrying its link.
                                        @Override
                                        public java.util.List<cloud.jengu.dbo.work.RunChain.Link>
                                                links(cloud.jengu.dbo.work.Run run) {
                                            return TrailLinks.of(engine, run);
                                        }

                                        // What came back on a crossing, held
                                        // beside the run and never in it.
                                        @Override
                                        public java.util.Optional<String> held(
                                                cloud.jengu.dbo.work.Run run) {
                                            javax.sql.DataSource on =
                                                    tenantDataSources.get(spec.code());
                                            return run.crossing() == null || on == null
                                                    ? java.util.Optional.empty()
                                                    : HeldAnswers.held(on, run.crossing().id());
                                        }

                                        // An opening is an access entry on the
                                        // DOCUMENT with the run as its occasion,
                                        // beside every other reading of it —
                                        // the same join the run-occasioned read
                                        // carries, so "who read this" and
                                        // "what did this task open" meet on it.
                                        @Override
                                        public void opened(cloud.jengu.dbo.work.Run run,
                                                String by, String typeName, String id,
                                                cloud.jengu.dbo.work.RunChain.Link link) {
                                            java.util.Map<String, String> detail =
                                                    new java.util.LinkedHashMap<>();
                                            detail.put("by", by);
                                            detail.put("run", run.key());
                                            detail.put("previous", link.previous());
                                            detail.put("link", link.link());
                                            if (link.signature() != null) {
                                                detail.put("signature", link.signature());
                                            }
                                            underRun(run, () -> engine.recordCustom("access",
                                                    typeName, id, detail));
                                        }

                                        private void underRun(cloud.jengu.dbo.work.Run run,
                                                Runnable write) {
                                            String outer = cloud.jengu.dbo.core.api.Caller.run();
                                            cloud.jengu.dbo.core.api.Caller.setRun(run.key());
                                            try {
                                                write.run();
                                            } finally {
                                                if (outer == null) {
                                                    cloud.jengu.dbo.core.api.Caller.clearRun();
                                                } else {
                                                    cloud.jengu.dbo.core.api.Caller.setRun(outer);
                                                }
                                            }
                                        }
                                    },
                                    // The enrolment keys, from the same
                                    // authority that validated the token: what
                                    // a participant holds is what it is sealed to.
                                    new cloud.jengu.dbo.runner.Lane.Keys() {
                                        @Override
                                        public java.util.Optional<cloud.jengu.dbo.core.api.seal.ParticipantKey>
                                                of(String named) {
                                            return authority.participantKey(holder(named));
                                        }

                                        @Override
                                        public java.util.Optional<cloud.jengu.dbo.core.api.seal.SigningKey>
                                                signing(String named) {
                                            return authority.signingKey(holder(named));
                                        }

                                        // The asker's own name means the
                                        // asker's credential; any other
                                        // name — a routee — is its own.
                                        private String holder(String named) {
                                            return named.equals(identity.name()) ? asker : named;
                                        }

                                        // A participant reads the records held
                                        // to an organisation its step names.
                                        @Override
                                        public java.util.Set<String> readsHeldTo(String step) {
                                            return spec.steps().stream()
                                                    .filter(one -> one.code().equals(step))
                                                    .findFirst()
                                                    .map(one -> java.util.Set.copyOf(
                                                            one.readsHeldTo()))
                                                    .orElse(java.util.Set.of());
                                        }
                                    },
                                    // Nothing here says when work appears: a
                                    // participant over this door polls.
                                    null,
                                    runResults,
                                    // A step reaches the secrets it declares.
                                    new cloud.jengu.dbo.runner.Lane.Secrets() {
                                        @Override
                                        public java.util.Optional<byte[]> reach(
                                                cloud.jengu.dbo.work.Run run, String by,
                                                String name) {
                                            return reachSecret(spec, engine, run, by, name);
                                        }

                                        @Override
                                        public boolean declaredBy(String step) {
                                            return spec.steps().stream().anyMatch(one ->
                                                    one.code().equals(step)
                                                            && !one.secrets().isEmpty());
                                        }
                                    }),
                                contacts, laneRuns, laneDeclarations, heartbeatLimit, asker,
                                () -> places.contains(spec.code()),
                                java.time.Duration.ofMillis(roundMillis));
                    };
            // The same lane on the store's own stream, for a participant that
            // connects to the substrate and to nothing else: a door per tenant
            // on the substrate, guarded by the same authority and the same
            // participation scope. Opened here only if somebody can already
            // use it, and before the HTTP door so a door that fails to open
            // leaves nothing mounted that a retry would trip over; otherwise
            // when somebody who can is enrolled.
            // One dispatch for every transport this tenant is reached by:
            // the token's door, the stream's signed asks, and whatever a
            // host carries the verbs over itself.
            WorkGrants workGrants = new WorkGrants(authority);
            final String placeOf = spec.code();
            // The calls this tenant makes to its places, held here in memory
            // and answered over the requests its places hold open
            // (decision 014): nothing of a call outlives its answer.
            // Its places check each call's asker themselves, against the keys
            // this tenant's authority signs its people in with — the authority
            // serving it when they ask, not the one it came up with: a tenant
            // brought up again has an authority of its own, and the registry
            // outlives it.
            cloud.jengu.dbo.runner.transport.PlaceCalls toItsPlaces = placeCalls.computeIfAbsent(
                    spec.code(), code -> new cloud.jengu.dbo.runner.transport.PlaceCalls(() -> {
                        cloud.jengu.dbo.auth.TenantAuthority vouching = authority(code);
                        return vouching == null ? null
                                : new cloud.jengu.dbo.runner.transport.Calls.Vouching(vouching.issuer(),
                                        vouching.jwksJson());
                    }));
            cloud.jengu.dbo.runner.transport.LaneVerbService verbs =
                    new cloud.jengu.dbo.runner.transport.LaneVerbService(workGrants,
                            workGrants, laneFactory, () -> placeServedBy(placeOf), toItsPlaces);
            verbServices.put(spec.code(), verbs);
            openTheDoorIfWanted(spec.code(), authority, verbs, claimable);
            // And on every carrier a host registered, which chose to carry
            // the stream and so is not asked whether anybody can use it.
            carried.keySet().forEach(carrier -> openOn(carrier, spec.code()));
            String provider = managementCode;
            if (provider != null && !provider.equals(spec.code())) {
                // A PARTNER COMES THROUGH THE PROVIDER. For a tenant the
                // provider is the service, so its authority is the one trusted
                // here, and nobody it has not vouched for: a token it issued
                // is admitted as the partner it names, and only while this
                // tenant's register names that partner on a row it has not
                // declined or withheld — asked per token, so that withdrawing
                // is a line in this tenant's declaration and nothing more.
                // The provider's own people come the same way, to the work
                // this tenant hands the provider and nothing else, and on
                // the same per-token terms: a row withdrawn stops them at
                // the next request.
                final String code = spec.code();
                authority.trust(partnerIssuer(authority.issuer(), code, provider),
                        () -> authorities.get(provider).jwksJson(),
                        claims -> admittedPartner(code, claims),
                        claims -> handedToPeople(code));
            }
            sharedServer.createContext(workPath, new cloud.jengu.dbo.runner.http.LaneHandler(
                    workPath, verbs));
            // Kept for the writeback, after the doors are mounted from it: a
            // fleet consumer reports through this and nothing else.
            laneFactories.put(spec.code(), laneFactory);
            // An enrolment is what makes the door worth its cost, so it is
            // also what opens it — on its own thread, because the enrolment
            // is somebody else's write and a door is a durable layer coming up.
            final String doorFor = spec.code();
            leftBehind.add(authority.whenASignerIsEnrolled(enrolled -> {
                if (substrate != null && !doors.containsKey(doorFor)) {
                    Thread.ofVirtual().name("dbo-lane-door-opening-" + doorFor)
                            .start(() -> openTheDoorLater(doorFor));
                }
            }));
            workContexts.put(spec.code(), workPath);
            // The step door stood here too, behind `!spec.steps().isEmpty()`.
            // Same conversion, same place below.
            // What a deployment reading its fleet asks about this tenant's
            // work. Beside replication rather than as a verb on the lane: a
            // lane is what one participant may do, and an operator asking
            // what state the work is in is not a participant act.
            String fleetPath = "/t/" + spec.code() + "/fleet";
            sharedServer.createContext(fleetPath,
                    new FleetHandler(authority,
                            new cloud.jengu.dbo.work.Runs(runtime.engine()), fleetPath));
            fleetContexts.put(spec.code(), fleetPath);
            // The replication surface: the same asymmetry one layer up.
            // Declarations flow cloud → replica, so the cloud is the side
            // that must PRODUCE outbound batches, and it is the side that
            // cannot hold a Lanes — pull-not-push does not move that, because
            // whoever pulls, the cloud still builds the batch.
            //
            // The door serves the tenant's lane; it does not own one. The
            // lane's bookkeeping is records in this tenant's store, so a
            // second Lanes over the same store would be a second set of
            // cursors for one peer — which is why the door and the framework's
            // own consumers are handed the same object.
            String replicationPath = "/t/" + spec.code() + "/replication";
            sharedServer.createContext(replicationPath, new cloud.jengu.dbo.sync.http.LanesHandler(
                    replicationPath, new ReplicationGrants(authority),
                    runtime::replication));
            replicationContexts.put(spec.code(), replicationPath);
        }
        // The surfaces whose condition is a fact about the tenant, mounted by
        // the activities that declared it. The doors above are still mounted
        // inline because their condition is the enclosing block itself; these
        // four each carried an `if` of their own, derived here from the spec's
        // shape, and each of those is now a selector beside the thing it
        // governs — where a missing one would be a statement rather than the
        // silence that put subscription dispatch on every tenant.
        //
        // Into the SAME list the dispatch point filled, which teardown already
        // holds: an activity registered here returns what it wants closed when
        // the tenant goes, and a second list would be a second place to
        // remember. dbo's own four return nothing, because a mounted context
        // comes down with the rest of them.
        leftBehind.addAll(activities.runAt(TenantPoint.SURFACES,
                new TenantActivities.Provisioned(facts, db.dataSource(), store,
                        version.domain(), spec, authority, runtime, guard,
                        vaults.get(spec.code()), laneRuns),
                (name, failed) -> LOG.warn("tenant {}: activity {} failed at {}",
                        spec.code(), name, TenantPoint.SURFACES.spelling(), failed)));
        // Its listeners told too. A listener could select this point and was
        // never called at it, which is a registration that reads as accepted
        // and does nothing for the life of the deployment.
        reached(TenantPoint.SURFACES, facts);
        wireDependencies(spec, runtime, db.dataSource());
        readyOnItsFace(spec, runtime);
        readyOnItsZones(spec);
        if (spec.faceRoot()) {
            // Filled before it is published: a dependent that wires against
            // an empty root would stream nothing and serve with no definitions
            // to validate against.
            //
            // From an image when there is one for this release, because a root
            // reading the packages through is the same half minute every root
            // on this face has already spent. The vocabulary a root would put
            // in its own tables on the way past is in the image too — it lives
            // in the schema the image is of — so nothing is left to replay.
            faceRootTakesItsFace(spec, engine, store, runtime, db.dataSource());
        }
        // The engine's own vocabularies land after the face's definitions,
        // because publishing one validates it, and validating needs the
        // view — which is built from the definitions a root has just loaded
        // or a subscriber has just drained. Published before them, the view
        // was built from the carried packages instead, at every mount.
        long vocabularyAt = System.currentTimeMillis();
        publishVocabularies(spec.code(), engine, store, terminology, version);
        LOG.info("tenant bring-up cost: code={} facade={}ms vocabulary={}ms",
                spec.code(), facadeMillis, System.currentTimeMillis() - vocabularyAt);
        // Published only now: wired, mounted, and safe to be somebody's
        // upstream.
        // Everything the deployment's key wrapped is under the working key
        // now, so the deployment's key opens nothing of this tenant's again.
        WorkingKeys.Held held = workingKeys.get(spec.code());
        if (held != null && held.moving()) {
            WorkingKeys.moved(new PgObjectStore(db.dataSource(),
                    cloud.jengu.dbo.auth.IdentityModel.registrations()));
            workingKeys.put(spec.code(), new WorkingKeys.Held(held.key(), held.index(), false));
        }
        // The parameters it authored are in force only once its definitions
        // round has read them: a store opened again holds them, and nothing
        // will arrive to say so.
        staleIndexes.opened(spec.code());
        runtimes.put(spec.code(), runtime);
        mounting.remove(spec.code());
        cutWhatOthersWillComeUpFrom(spec);
        // The owner's configuration, at the ref the declaration names, once
        // the tenant serves. Owed rather than thrown: a repository not there
        // yet is said once and read again on the next pass.
        // Nothing to apply until something is pushed: a tenant starts with an
        // empty repository, and its first configuration arrives by a push.
        ConfigurationHandler.Owners owned = owners.get(spec.code());
        if (owned != null) {
            owe(spec.code(), "applying its owner's configuration", () -> {
                if (ConfigRepository.holds(db.dataSource(), spec.code(),
                        spec.configuration().ref())) {
                    owned.apply(null, "dbo", false);
                }
            });
        }
        // And at a place, what that configuration applied here before the
        // place left it to its origin, wherever it holds the origin's version
        // back. Released here; the stream's next pass applies what it parked.
        if (places.contains(spec.code())) {
            owe(spec.code(), "releasing what its owner's configuration applied here",
                    () -> releaseWhatItsConfigurationApplied(spec.code()));
        }
        owe(spec.code(), "announcing it to the host", () -> listener.tenantUp(runtime));
    }

    private void releaseWhatItsConfigurationApplied(String code) {
        java.util.Map<String, String> shadowing = new java.util.LinkedHashMap<>();
        for (cloud.jengu.dbo.sync.ContentSyncEngine engine
                : syncEngines.getOrDefault(code, java.util.List.of())) {
            for (cloud.jengu.dbo.sync.ContentSyncEngine.ShadowedEvent parked
                    : engine.shadowedEvents()) {
                if (parked.shadowedBy() != null) {
                    shadowing.put(parked.shadowedBy(), parked.typeName());
                }
            }
        }
        if (shadowing.isEmpty()) {
            return;
        }
        OwnersConfiguration.Released released = OwnersConfiguration.releasedAtAPlace(code,
                runStores.get(code), shadowing);
        if (released.byAccount() + released.byHandling() > 0) {
            LOG.info("tenant {} released {} records its owner's configuration applied before "
                    + "it was a place: {} by its account, {} as types only the configuration "
                    + "writes", code, released.byAccount() + released.byHandling(),
                    released.byAccount(), released.byHandling());
        }
        if (released.unfound() > 0) {
            LOG.warn("tenant {} keeps {} entries of its owner's configuration whose records "
                    + "no lookup finds while records of their types still shadow the origin's",
                    code, released.unfound());
        }
    }

    /**
     * The type this tenant keeps identities on, or null if it keeps none.
     *
     * <p>Read from the spec rather than assumed, because assuming it would be
     * the wiring knowing a domain: {@code Person} is the FHIR face's answer and
     * another face's would be a different word. A tenant serving neither has no
     * identification surface, which is a legitimate deployment rather than a
     * gap — a store of gadgets identifies nobody.
     */
    private static String identityTypeOf(TenantSpec spec) {
        for (cloud.jengu.dbo.fhir.common.FhirTypeConfig type : spec.types()) {
            if ("Person".equals(type.typeName())) {
                return type.typeName();
            }
        }
        return null;
    }

    /**
     * What a second place of this tenant reads: its definitions, and the
     * records of the types it takes from upstream — read from the declaration
     * it is serving now, so a redeclared dependency changes what a place may
     * read without the door being remounted.
     *
     * <p>Nothing else the tenant authors is on it. That travels as work, to
     * the place that performs it and back as what the run wrote. What it
     * authorised of its register is the exception, since a place acts on it.
     */
    private java.util.Optional<cloud.jengu.dbo.runner.transport.Place> placeServedBy(String code) {
        TenantRuntime serving = runtimes.get(code);
        if (serving == null) {
            return java.util.Optional.empty();
        }
        java.util.Set<String> takenFromUpstream = new java.util.LinkedHashSet<>();
        for (TenantSpec.Dependency dependency : serving.spec().dependencies()) {
            for (String type : dependency.types()) {
                if (!cloud.jengu.dbo.fhir.common.FaceDefinitions.isDefinition(type)) {
                    takenFromUpstream.add(type);
                }
            }
        }
        String faceChain = serving.spec().dependencies().stream()
                .filter(TenantSpec.Dependency::face).map(TenantSpec.Dependency::name)
                .findFirst().map(root -> "sync." + root + "." + code + ".definitions")
                .orElse(null);
        return java.util.Optional.of(new cloud.jengu.dbo.runner.transport.Place(
                serving.feed(), serving.definitionsFeed(), takenFromUpstream, serving.grain(),
                () -> declaredAs.get(code),
                ids -> syncEngines.getOrDefault(code, java.util.List.of()).stream()
                        .filter(engine -> engine.name().equals(faceChain))
                        .findFirst()
                        .map(engine -> engine.streamedAmong(ids))
                        .orElse(java.util.Set.of()),
                // Taken only by a tenant that keeps a trail of its own, and
                // through the one port that writes an entry recorded elsewhere.
                serving.engine() instanceof cloud.jengu.dbo.core.api.AuditReplay replay
                        && tenantDataSources.get(code) != null
                        ? participant -> PlaceTrails.of(tenantDataSources.get(code), replay,
                                participant)
                        : null,
                // The runs a place performed and what they produced, applied as
                // the place's: filed under the credential that hands them, the
                // runs mirrored beside this tenant's own.
                participant -> new cloud.jengu.dbo.runner.transport.Handover() {
                    @Override
                    public Taken handed(Object batch) {
                        cloud.jengu.dbo.sync.Lanes.Batch handed = cloud.jengu.dbo.core.wire
                                .RecordWire.decode(batch, cloud.jengu.dbo.sync.Lanes.Batch.class);
                        // FILED BY THE CREDENTIAL, never by the name the batch
                        // carries: a place hands its work as itself and as nobody
                        // else, exactly as it hands its trail.
                        cloud.jengu.dbo.sync.Lanes.Applied applied = serving.replication()
                                .applyFromAPlace(participant, new cloud.jengu.dbo.sync.Lanes.Batch(
                                        handed.epoch(), participant, handed.cursor(),
                                        handed.items(), handed.contentCursor()));
                        return new Taken(applied.applied(), applied.skipped(), applied.refused(),
                                applied.held(), applied.kept());
                    }

                    // Answered for the credential, as its work is filed.
                    @Override
                    public java.util.List<String> holds(java.util.List<String> versions) {
                        return serving.replication().heldFromAPlace(participant, versions);
                    }

                    // Read from the trail, the one place the tenant said it:
                    // each write-back it kept on this place, by the place's
                    // record, whichever version it was.
                    @Override
                    public java.util.List<String> declined(String after, int limit) {
                        java.util.TreeMap<String, String> byId = new java.util.TreeMap<>();
                        String prefix = "write-back " + participant + " ";
                        try (java.util.stream.Stream<cloud.jengu.dbo.core.api.StoredObject> said =
                                cloud.jengu.dbo.core.api.Answered.pagedBy(serving.engine()::page,
                                        cloud.jengu.dbo.core.api.Criteria.of("AuditEntry").eq(
                                                "code", cloud.jengu.dbo.core.api.EnvelopeValue.of(
                                                        "write-back." + cloud.jengu.dbo.sync.Lanes
                                                                .Untaken.KEPT_ON_THE_PLACE)))) {
                            said.forEach(entry -> {
                                Object forwarded = ((java.util.Map<?, ?>) Json
                                        .parse(new String(entry.payload(),
                                                java.nio.charset.StandardCharsets.UTF_8)))
                                        .get("forwarded");
                                if (!(forwarded instanceof String key) || !key.startsWith(prefix)) {
                                    return;
                                }
                                String[] version = key.substring(prefix.length()).split("/");
                                if (version.length == 3 && (after == null
                                        || version[1].compareTo(after) > 0)) {
                                    byId.put(version[1], version[0] + "/" + version[1]);
                                }
                            });
                        }
                        return byId.values().stream().limit(limit).toList();
                    }

                    // Addressed to the credential, as its work is filed by it.
                    @Override
                    public Object toPerform(String through) {
                        return cloud.jengu.dbo.core.wire.RecordWire.encode(serving.replication()
                                .toBePerformedAt(participant, through, PERFORMED_AT_ONCE));
                    }

                    // Only what the credential handed, as its work is filed.
                    @Override
                    public Object brought(java.util.List<String> references) {
                        return cloud.jengu.dbo.core.wire.RecordWire.encode(serving.replication()
                                .broughtFor(participant, references));
                    }
                },
                // The one record of all it authors a place acts on.
                new AuthorisationFeed(() -> authorisationsOf(serving).current(),
                        authorisationHanded.computeIfAbsent(code,
                                tenant -> new ConcurrentHashMap<>())))
                // What each place made, as its records were filed when it handed them home: never
                // sent back to it, where it would arrive as this tenant's copy of its own record.
                .madeBy((participant, ids) -> tenantDataSources.get(code) == null ? java.util.Set.of()
                        : PlaceOrigins.madeBy(tenantDataSources.get(code),
                                versions.require(serving.spec().face()).domain(), participant, ids)));
    }

    /**
     * How a place reads its origin: the origin's records, and its definitions
     * both whole and without the face — the place reads the second when it
     * has a face root of its own beside it, and the first when it has none.
     */
    public record OriginFeeds(ChangeFeed records, ChangeFeed definitions,
            ChangeFeed definitionsWithoutTheFace,
            /** Where the place hands its own trail, or null for a link that carries none. */
            cloud.jengu.dbo.runner.transport.Trail trail,
            /** Where the place hands the work it did, or null for a link that carries none. */
            cloud.jengu.dbo.runner.transport.Handover work,
            /** What the tenant authorised of its register, or null for a link that carries none. */
            ChangeFeed authorisation) {

        /** A link that carries no authorisation. */
        public OriginFeeds(ChangeFeed records, ChangeFeed definitions,
                ChangeFeed definitionsWithoutTheFace,
                cloud.jengu.dbo.runner.transport.Trail trail,
                cloud.jengu.dbo.runner.transport.Handover work) {
            this(records, definitions, definitionsWithoutTheFace, trail, work, null);
        }

        /** A link that carries no trail: the place keeps its own. */
        public OriginFeeds(ChangeFeed records, ChangeFeed definitions,
                ChangeFeed definitionsWithoutTheFace) {
            this(records, definitions, definitionsWithoutTheFace, null, null);
        }

        /** A link that carries the trail and no work. */
        public OriginFeeds(ChangeFeed records, ChangeFeed definitions,
                ChangeFeed definitionsWithoutTheFace,
                cloud.jengu.dbo.runner.transport.Trail trail) {
            this(records, definitions, definitionsWithoutTheFace, trail, null);
        }
    }

    /**
     * Serves a tenant here as a second place of the tenant of the same code
     * elsewhere.
     *
     * <p>Said before the tenant is declared, by whatever brings its
     * declaration: a place is brought up from its origin rather than from the
     * upstreams its declaration names, which run where the origin does. Its
     * declaration is the origin's own, unchanged — what makes it a place is
     * where it came from.
     */
    public void servesAPlaceOf(String code) {
        places.add(code);
    }

    /**
     * How a place reads its origin from now on, or null when it cannot — the
     * link is down or synchronisation is off.
     *
     * <p>A place that cannot read its origin keeps serving what it holds; a
     * place serving already is rewired at once, so the change needs no
     * redeclaration and moves no position: the origin keeps it.
     */
    public void readsItsOriginThrough(String code, OriginFeeds feeds) {
        if (feeds == null) {
            originFeeds.remove(code);
        } else {
            originFeeds.put(code, feeds);
        }
        TenantRuntime serving = runtimes.get(code);
        javax.sql.DataSource on = tenantDataSources.get(code);
        if (serving != null && on != null && places.contains(code)) {
            wirePlace(serving.spec(), serving, on);
        }
    }

    /**
     * A place's streams: every type its declaration takes from upstream, read
     * from its origin, which holds them already composed; and its
     * definitions, which carry the face.
     *
     * <p><b>The face from a root beside it, where there is one.</b> A face is
     * most of a tenant's definitions and is the same rows wherever the
     * release is the same, so a site runs a face root of its own and the
     * place takes the face from it through the ordinary chain — images
     * included — and reads from its origin only the definitions that are not
     * the face: its own types and what its upstreams publish. With no root
     * beside it, the place takes the face from its origin with the rest.
     *
     * <p>No grain at the origin and no manifest: the origin reassembles what
     * it stores in parts before it answers, and has already narrowed its
     * definitions to what this tenant validates against.
     */
    private void wirePlace(TenantSpec spec, TenantRuntime runtime, javax.sql.DataSource on) {
        String origin = spec.code();
        OriginFeeds feeds = originFeeds.getOrDefault(spec.code(), new OriginFeeds(
                new Unreachable(origin), new Unreachable(origin), new Unreachable(origin),
                null, null, new Unreachable(origin)));
        if (feeds.trail() != null) {
            trailPushers.put(spec.code(), new TrailPusher(on, feeds.trail()));
        } else {
            trailPushers.remove(spec.code());
        }
        if (feeds.work() != null) {
            // Asked of the declaration it serves each round, not of this one:
            // a pusher holding the processes it was wired with goes on
            // handing those whatever the tenant declares after.
            runsPushers.put(spec.code(), new RunsPusher(runtime.replication(), feeds.work(),
                    () -> java.util.Optional.ofNullable(runtimes.get(origin))
                            .map(serving -> RunsPusher.processesOf(serving.spec()))
                            .orElse(java.util.Set.of()),
                    runsPushers.get(spec.code()),
                    new RunsPusher.Marks() {
                        private final String domain = versions.require(spec.face()).domain();

                        @Override
                        public java.util.List<String> unmarkedAfter(String after, int limit) {
                            return cloud.jengu.dbo.postgres.HeldHereAlone.unmarkedAfter(on,
                                    domain, after, limit);
                        }

                        @Override
                        public void declined(java.util.List<String> kept) {
                            cloud.jengu.dbo.postgres.KeptOnThePlace.declined(on, domain, kept);
                        }

                        @Override
                        public java.util.Set<String> declinedTypes() {
                            return cloud.jengu.dbo.postgres.KeptOnThePlace.in(on, domain).types()
                                    .keySet();
                        }
                    }));
        } else {
            runsPushers.remove(spec.code());
            keptAtPlaces.remove(spec.code());
        }
        FhirVersion version = versions.require(spec.face());
        TenantSpec.Dependency face = faceChainOf(spec);
        TenantRuntime root = face == null ? null : runtimes.get(face.name());
        java.util.Set<String> definitions = new java.util.LinkedHashSet<>(CRITICAL_ON_THE_FACE);
        java.util.Set<String> records = new java.util.LinkedHashSet<>();
        for (TenantSpec.Dependency dependency : spec.dependencies()) {
            for (String type : dependency.types()) {
                (cloud.jengu.dbo.fhir.common.FaceDefinitions.isDefinition(type)
                        ? definitions : records).add(type);
            }
        }
        java.util.List<cloud.jengu.dbo.sync.ContentSyncEngine> engines = new java.util.ArrayList<>();
        if (root != null) {
            // The face chain as any subscriber of a root has it: same stream,
            // same name, same consumer on the root's feed.
            engines.add(withRuns(spec, new cloud.jengu.dbo.sync.ContentSyncEngine(
                    new cloud.jengu.dbo.sync.ContentDependency(face.name(),
                            java.util.Set.copyOf(face.types()), java.util.Set::<String>of),
                    root.definitionsFeed(), runtime.engine(), on,
                    cloud.jengu.dbo.core.api.Domains.DEFINITIONS, version.payloadVersion(),
                    CONVERTERS, "sync." + face.name() + "." + spec.code() + ".definitions",
                    root.grain(), runtime.grain())));
        }
        if (!records.isEmpty()) {
            engines.add(withRuns(spec, new cloud.jengu.dbo.sync.ContentSyncEngine(
                    new cloud.jengu.dbo.sync.ContentDependency(origin, java.util.Set.copyOf(records)),
                    feeds.records(), runtime.engine(), on, version.domain(),
                    version.payloadVersion(), CONVERTERS,
                    "sync." + origin + "." + spec.code(), null, runtime.grain())
                    .fromItsTenantToAPlace()));
        }
        engines.add(withRuns(spec, new cloud.jengu.dbo.sync.ContentSyncEngine(
                new cloud.jengu.dbo.sync.ContentDependency(origin,
                        java.util.Set.copyOf(definitions), java.util.Set::<String>of),
                root != null ? feeds.definitionsWithoutTheFace() : feeds.definitions(),
                runtime.engine(), on,
                cloud.jengu.dbo.core.api.Domains.DEFINITIONS, version.payloadVersion(),
                CONVERTERS, "sync." + origin + "." + spec.code() + ".definitions",
                null, runtime.grain())));
        if (feeds.authorisation() != null) {
            // Into the work domain, where the origin keeps it: the place's
            // register reads it there as the origin's reads its own.
            engines.add(withRuns(spec, new cloud.jengu.dbo.sync.ContentSyncEngine(
                    new cloud.jengu.dbo.sync.ContentDependency(origin,
                            java.util.Set.of(RegisterAuthorisations.TYPE)),
                    feeds.authorisation(), runtime.engine(), on,
                    cloud.jengu.dbo.work.WorkModel.DOMAIN,
                    RegisterAuthorisations.registrations(true).get(0).payloadVersion(),
                    CONVERTERS, authorisationStreamOf(spec.code()), null, null)));
        }
        syncEngines.put(spec.code(), java.util.List.copyOf(engines));
    }

    /** The stream a place of this tenant reads its origin's authorisation on. */
    private static String authorisationStreamOf(String code) {
        return "sync." + code + "." + code + ".authorisation";
    }

    /** The dependency a tenant takes its face through, or null when it names none. */
    private static TenantSpec.Dependency faceChainOf(TenantSpec spec) {
        return spec.dependencies().stream().filter(TenantSpec.Dependency::face)
                .findFirst().orElse(null);
    }

    /**
     * A place is ready when it has taken what its origin holds — or, when the
     * origin cannot be reached, when it holds what it was given before.
     *
     * <p>The second is the reason a place exists: a site restarted while the
     * link is down serves what it last received, and is behind by a distance
     * its origin can read. A place that has never received anything has
     * nothing to serve, and waits for its origin as any tenant waits for an
     * upstream.
     */
    private void readyAsAPlace(TenantSpec spec, TenantRuntime runtime) {
        String origin = spec.code();
        TenantSpec.Dependency face = faceChainOf(spec);
        if (face != null && runtimes.containsKey(face.name())) {
            // The face first, from the root beside it, exactly as a subscriber
            // of that root takes it — image, chain and all.
            readyOnItsFaceChain(spec, runtime);
        }
        long began = System.currentTimeMillis();
        int carried = 0;
        String fromTheOrigin = "sync." + origin + "." + spec.code();
        java.util.List<cloud.jengu.dbo.sync.ContentSyncEngine> streams =
                syncEngines.getOrDefault(spec.code(), java.util.List.of()).stream()
                        .filter(engine -> engine.name().equals(fromTheOrigin)
                                || engine.name().startsWith(fromTheOrigin + "."))
                        .toList();
        try {
            for (cloud.jengu.dbo.sync.ContentSyncEngine stream : streams) {
                int events;
                do {
                    events = stream.syncOnce(500);
                    carried += events;
                } while (events > 0);
                readToTheEnd.put(stream.name(), java.time.Instant.now());
            }
        } catch (RuntimeException away) {
            if (!unreachable(away)) {
                throw away;
            }
            // Served before is the test, by whatever path the place came to
            // hold what it holds: its origin's streams, the runs a lane brings
            // it, its own people's writes. Whether a stream applied anything
            // answers only the first, and a place seeded by runs was taken for
            // one that had never received anything.
            boolean holds = hasServed(spec.code()) || streams.stream().anyMatch(
                    cloud.jengu.dbo.sync.ContentSyncEngine::holdsAnything);
            if (!holds) {
                if (placesWaiting.add(spec.code())) {
                    LOG.warn("tenant {} is a place of {} that has never served, and its origin "
                            + "cannot be reached ({}); it waits for its origin", spec.code(),
                            origin, away.getMessage());
                }
                throw new UpstreamNotReady(spec.code(), origin);
            }
            LOG.warn("tenant {} cannot reach its origin {} ({}); serving what it holds",
                    spec.code(), origin, away.getMessage());
        }
        placesWaiting.remove(spec.code());
        hasServedNow(spec.code());
        runtime.store().shapesChanged();
        LOG.info("tenant {} is a place of {}: events={} in {}ms", spec.code(), origin, carried,
                System.currentTimeMillis() - began);
    }

    /** Places said once to be waiting for an origin they have never served without. */
    private final java.util.Set<String> placesWaiting = ConcurrentHashMap.newKeySet();

    /**
     * Whether this place has come up before, from its origin or from what it
     * held. Kept in the place's own database, beside what it serves, so a
     * site switched on with its link down knows it from its own disk.
     */
    private boolean hasServed(String code) {
        javax.sql.DataSource on = tenantDataSources.get(code);
        if (on == null) {
            return false;
        }
        try (java.sql.Connection c = on.getConnection()) {
            servedTable(c);
            try (java.sql.PreparedStatement ps = c.prepareStatement(
                    "SELECT 1 FROM state.place_served LIMIT 1");
                    java.sql.ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (java.sql.SQLException unreadable) {
            return false;
        }
    }

    /** Recorded as this place comes up, once. */
    private void hasServedNow(String code) {
        javax.sql.DataSource on = tenantDataSources.get(code);
        if (on == null) {
            return;
        }
        try (java.sql.Connection c = on.getConnection()) {
            servedTable(c);
            try (java.sql.PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO state.place_served (since)
                    SELECT now() WHERE NOT EXISTS (SELECT 1 FROM state.place_served)""")) {
                ps.executeUpdate();
            }
        } catch (java.sql.SQLException notKept) {
            // Said and carried on: the place is up, and what is lost is only
            // that the next bring-up with the link down knows it served.
            LOG.warn("tenant {} came up, and that it has served could not be kept: {}", code,
                    notKept.getMessage());
        }
    }

    private static void servedTable(java.sql.Connection c) throws java.sql.SQLException {
        try (java.sql.PreparedStatement ps = c.prepareStatement(
                "CREATE TABLE IF NOT EXISTS state.place_served (since timestamptz NOT NULL)")) {
            ps.execute();
        }
    }

    /** Whether this failure is the far side not answering, rather than anything it said. */
    private static boolean unreachable(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof cloud.jengu.dbo.core.api.StoreUnreachableException) {
                return true;
            }
        }
        return false;
    }

    /**
     * The feed of an origin this place cannot read right now. Every read says
     * so as the link going quiet says it, so the place is treated exactly as
     * one whose link went quiet: it serves what it holds, and the round
     * tries again.
     */
    private record Unreachable(String origin) implements ChangeFeed {

        private cloud.jengu.dbo.core.api.StoreUnreachableException away() {
            return new cloud.jengu.dbo.core.api.StoreUnreachableException(
                    "the origin " + origin + " is not being read: no link, or synchronisation "
                            + "is off");
        }

        @Override
        public cloud.jengu.dbo.core.api.feed.FeedChunk<cloud.jengu.dbo.core.api.feed.FeedItem> read(
                String cursor, int limit) {
            throw away();
        }

        @Override
        public cloud.jengu.dbo.core.api.feed.FeedChunk<cloud.jengu.dbo.core.api.feed.FeedItem> readFor(
                String consumer, int limit) {
            throw away();
        }

        @Override
        public void ack(String consumer, String cursor) {
            throw away();
        }

        @Override
        public void resetConsumer(String consumer, String cursor) {
            throw away();
        }

        @Override
        public String cursorOf(String consumer) {
            throw away();
        }

        @Override
        public long lag(String consumer) {
            throw away();
        }
    }

    /**
     * REQ-DBO-SYNC-SPEC-DECLARED: one stream engine per declared
     * dependency, upstream feed → this tenant's store. The consumer id
     * carries the DEPENDENT's code — the ack cursor lives in the upstream's
     * feed, and two dependents of the same upstream must not share one. A
     * fresh consumer starts at the feed's beginning, so a newly declared
     * dependency catches up from full history
     * (REQ-DBO-SYNC-FULL-HISTORY-CATCH-UP).
     */
    private void wireDependencies(TenantSpec spec, TenantRuntime runtime,
            javax.sql.DataSource on) {
        if (places.contains(spec.code())) {
            wirePlace(spec, runtime, on);
            return;
        }
        if (spec.dependencies().isEmpty()) {
            // Nothing to wire, and nothing to clear: a tenant whose streams
            // have to go is one being taken down or rebuilt, and both go
            // through the teardown that removes them. A second place that
            // cleared them would be a second place to keep in agreement.
            return;
        }
        FhirVersion version = versions.require(spec.face());
        String domain = version.domain();
        String payloadVersion = version.payloadVersion();
        java.util.List<cloud.jengu.dbo.sync.ContentSyncEngine> engines = new java.util.ArrayList<>();
        for (TenantSpec.Dependency dependency : spec.dependencies()) {
            // A zone written in another version is read from its projection on
            // this face, already converted. The declaration still names the
            // zone: which projection serves it follows from this tenant's own
            // face, and is not a tenant's to know.
            TenantRuntime named = runtimes.get(dependency.name());
            String from = named == null ? dependency.name()
                    : ZoneProjections.servedBy(spec, dependency, named.spec().face());
            TenantRuntime upstream = runtimes.get(from);
            if (upstream == null) {
                // Bring-up order comes from Files.list, so a dependent can be
                // reached before the tenant it streams from. That is normal and
                // temporary — the scan retries — but the null used to travel to
                // upstream.feed() and arrive as a NullPointerException naming a
                // local variable. Say which tenant is waiting for which.
                throw new UpstreamNotReady(spec.code(), from);
            }
            java.util.Set<String> definitions = new java.util.LinkedHashSet<>();
            java.util.Set<String> records = new java.util.LinkedHashSet<>();
            for (String type : dependency.types()) {
                (cloud.jengu.dbo.fhir.common.FaceDefinitions.isDefinition(type)
                        ? definitions : records).add(type);
            }
            if (!records.isEmpty()) {
                engines.add(withRuns(spec, new cloud.jengu.dbo.sync.ContentSyncEngine(
                        new cloud.jengu.dbo.sync.ContentDependency(
                                dependency.name(), java.util.Set.copyOf(records)),
                        upstream.feed(), runtime.engine(), on,
                        domain, payloadVersion,
                        CONVERTERS,
                        // The name it has always had: renaming a consumer
                        // restarts it at the head of a feed it was halfway
                        // through.
                        "sync." + dependency.name() + "." + spec.code(),
                        // the upstream reassembles from ITS concepts; this
                        // tenant takes the result apart into its own
                        upstream.grain(), runtime.grain())));
            }
            if (!definitions.isEmpty()) {
                engines.add(withRuns(spec, new cloud.jengu.dbo.sync.ContentSyncEngine(
                        new cloud.jengu.dbo.sync.ContentDependency(
                                dependency.name(), java.util.Set.copyOf(definitions),
                                // Asked by type alone, so a face is sent whole.
                                // TODO(#388): narrowed to the declared types'
                                // closure, it withheld what the store itself
                                // reads — a transaction Bundle among them.
                                java.util.Set::<String>of),
                        upstream.definitionsFeed(), runtime.engine(), on,
                        // Its bookkeeping belongs beside the rows it is about,
                        // so what a face gave this tenant — the records, their
                        // origins and the cursor — is one schema and moves as
                        // one thing.
                        cloud.jengu.dbo.core.api.Domains.DEFINITIONS, payloadVersion,
                        CONVERTERS,
                        "sync." + dependency.name() + "." + spec.code() + ".definitions",
                        upstream.grain(), runtime.grain())));
            }
        }
        syncEngines.put(spec.code(), java.util.List.copyOf(engines));
    }

    /**
     * Both hops between the versions this store carries.
     *
     * <p>A stream picks by the version it is converting FROM, so carrying both
     * is what lets a zone serve tenants on a face older than its own as well
     * as newer. Only the upward one was here, which made a zone's reach a
     * one-way street for no reason anybody had decided.
     */
    private static final java.util.List<cloud.jengu.dbo.core.api.PayloadConverter> CONVERTERS =
            java.util.List.of(new cloud.jengu.dbo.fhir.r5.R4ToR5Converter(),
                    new cloud.jengu.dbo.fhir.r4.R5ToR4Converter());

    /**
     * Which image would bring this tenant up.
     *
     * <p>A tenant taking a zone written for another face wants the projection
     * that converted it — which holds the face and that zone together, already
     * across — and falls back to the face's own image when no such projection
     * has left one. Everyone else wants the face.
     *
     * <p>One projection only. A tenant taking two converted zones cannot come
     * up from either image alone, since an image is loaded into an empty
     * schema and the second would be refused; loading the face is still worth
     * more than loading nothing.
     */
    private String imageWantedBy(TenantSpec spec) {
        String only = null;
        for (TenantSpec.Dependency dependency : spec.dependencies()) {
            TenantRuntime named = runtimes.get(dependency.name());
            if (named == null) {
                continue;
            }
            String from = ZoneProjections.servedBy(spec, dependency, named.spec().face());
            if (!from.equals(dependency.name())) {
                if (only != null) {
                    return spec.face(); // two of them; neither is the whole answer
                }
                only = from;
            }
        }
        return only == null ? spec.face() : only;
    }

    /**
     * A projection leaves an image behind, once it holds what it converts.
     *
     * <p>Cut here rather than on demand, because the tenants that want it
     * cannot make it: an image of a converted zone can only come from the
     * tenant that did the converting. A face is different — anybody on the
     * face can cut one — which is why that is cut by whoever first wants it.
     *
     * <p>After the projection is published, so the cutting can find it, and
     * only when there is not one already for this release.
     */
    private void cutWhatOthersWillComeUpFrom(TenantSpec spec) {
        java.nio.file.Path directory = faceImages;
        if (directory == null || spec.faceRoot() || !FaceWarmup.cuttable(spec)) {
            return;
        }
        try {
            FaceWarmup.Outcome outcome = FaceWarmup.cut(this, spec.code(), directory);
            if (outcome instanceof FaceWarmup.Outcome.Cut cut) {
                LOG.info("projection {} left an image for the tenants of its zone: rows={}",
                        spec.code(), cut.manifest().rows());
            }
        } catch (java.io.IOException | RuntimeException couldNotCut) {
            LOG.warn("projection {} could not be cut, so its tenants read the zone through "
                    + "the chain: {}", spec.code(), withItsCauses(couldNotCut));
        }
    }

    /**
     * A tenant is not served a zone that does not survive the trip to its face.
     *
     * <p>A zone reaching a face it was not written in is converted at a
     * projection, and a definition that came out of that standing on nothing
     * is named there. This is where the naming costs something: a tenant whose
     * zone lost a definition on the way is refused, and told which one.
     *
     * <p><b>Refused rather than degraded.</b> The tenant would otherwise come
     * up, serve, and enforce the part of the zone that survived — which looks
     * exactly like enforcing the zone, and is the failure this whole path
     * exists to prevent. A zone is a set of rules somebody is relying on being
     * applied; most of one is not a smaller promise, it is a different one
     * nobody agreed to.
     *
     * <p>Only for a zone reached through a projection. A zone on the tenant's
     * own face is carried as written, so nothing about it can have been lost
     * in a conversion that never happened.
     */
    private void readyOnItsZones(TenantSpec spec) {
        for (TenantSpec.Dependency dependency : spec.dependencies()) {
            TenantRuntime named = runtimes.get(dependency.name());
            if (named == null) {
                continue;
            }
            String from = ZoneProjections.servedBy(spec, dependency, named.spec().face());
            if (from.equals(dependency.name())) {
                continue; // carried as written, nothing converted
            }
            java.util.List<ConvertedDefinitions.Unfounded> lost = whatTheVersionCouldNotCarry(from);
            if (!lost.isEmpty()) {
                throw new IllegalStateException(spec.code() + " declares zone '"
                        + dependency.name() + "', which is written for face '"
                        + named.spec().face() + "' and does not survive the trip to '"
                        + spec.face() + "': " + ConvertedDefinitions.said(lost)
                        + ". The zone is unservable on this face until that is resolved "
                        + "where it is published; serving most of a zone would be serving "
                        + "rules nobody agreed to.");
            }
        }
    }

    /**
     * Says, once, what a tenant holds that it cannot validate anything
     * against — which for a projection is what the version could not carry.
     *
     * <p>At INFO and by name: a count would say a zone is partly unservable
     * and leave somebody to work out which part, and the part is the whole of
     * what anybody can act on.
     */
    private void sayWhatTheVersionCouldNotCarry(String code) {
        java.util.List<ConvertedDefinitions.Unfounded> orphaned = whatTheVersionCouldNotCarry(code);
        if (!orphaned.isEmpty()) {
            LOG.info("tenant {}: {}", code, ConvertedDefinitions.said(orphaned));
        }
    }

    /**
     * What a projection could not carry across the version, named.
     *
     * <p>Asked of the projection because it is the one tenant holding both the
     * converted definitions and the face they were converted into — its
     * dependents hold the result and have nothing to compare it against. Asked
     * after its streams have run, because a base that is still on its way is
     * not a base that is missing.
     *
     * <p>Said rather than thrown. A zone that is partly unservable on a face
     * is a fact about that zone, and the tenants of it are refused where
     * readiness is decided; a projection that refused to come up would take
     * the servable part of the zone down with the rest.
     */
    public java.util.List<ConvertedDefinitions.Unfounded> whatTheVersionCouldNotCarry(
            String projection) {
        javax.sql.DataSource on = tenantDataSources.get(projection);
        return on == null ? java.util.List.of() : ConvertedDefinitions.unfounded(on);
    }

    /** What a tenant must have received from its face before it may serve. */
    static final java.util.Set<String> CRITICAL_ON_THE_FACE =
            java.util.Set.of("StructureDefinition", "SearchParameter", "ValueSet", "CodeSystem");

    /**
     * A tenant that subscribes to a face is not served until the definitions
     * it validates against have arrived.
     *
     * <p>Readiness on a zone is the existing rule — an upstream that is not
     * up stops bring-up until it is. A face adds what must have STREAMED:
     * a tenant served with search parameters in and structures still on the
     * way would validate against nothing and say so about every resource.
     * So the face chain is drained here, before the tenant is published,
     * rather than left to the reconciler's rounds — and the view rebuilt
     * once, because it was built before these records existed.
     *
     * <p>The chain itself is checked before it is drained: its upstream is a
     * root, and a root of this tenant's own face. A face chain never
     * converts — same version both ends, by construction — so a tenant on
     * one version subscribed to a root of another is refused as a
     * declaration disagreeing with itself.
     */
    private void readyOnItsFace(TenantSpec spec, TenantRuntime runtime) {
        if (places.contains(spec.code())) {
            readyAsAPlace(spec, runtime);
            return;
        }
        readyOnItsFaceChain(spec, runtime);
    }

    private void readyOnItsFaceChain(TenantSpec spec, TenantRuntime runtime) {
        java.util.Optional<TenantSpec.Dependency> face = spec.dependencies().stream()
                .filter(TenantSpec.Dependency::face).findFirst();
        if (face.isEmpty()) {
            return;
        }
        TenantRuntime root = runtimes.get(face.get().name());
        if (!root.spec().faceRoot()) {
            throw new IllegalStateException(spec.code() + ": '" + face.get().name()
                    + "' is declared as the face chain and is not a face root");
        }
        if (!root.spec().face().equals(spec.face())) {
            throw new IllegalStateException(spec.code() + " is face '" + spec.face()
                    + "' and subscribes to '" + face.get().name() + "', a root of face '"
                    + root.spec().face() + "' — a face chain does not convert");
        }
        for (String critical : CRITICAL_ON_THE_FACE) {
            if (!face.get().types().contains(critical)) {
                throw new IllegalStateException(spec.code() + ": the face chain does not carry "
                        + critical + ", and a tenant cannot serve without it");
            }
        }
        // However many streams carry it. A dependency's types are split by the
        // feed that carries them, and a face's are its definitions — so the
        // chain is usually one stream over the definitions feed, and is two
        // the moment a root also publishes something that is not a definition.
        String name = "sync." + face.get().name() + "." + spec.code();
        java.util.List<cloud.jengu.dbo.sync.ContentSyncEngine> chain = syncEngines
                .getOrDefault(spec.code(), java.util.List.of()).stream()
                .filter(engine -> engine.name().equals(name)
                        || engine.name().startsWith(name + "."))
                .toList();
        if (chain.isEmpty()) {
            throw new IllegalStateException(spec.code()
                    + ": the face chain was declared and not wired");
        }
        long began = System.currentTimeMillis();
        // The bytes first, when there are any to be had. What the streams do
        // afterwards is the same thing either way — read what the face has
        // published since they last looked — and after an image that is
        // whatever was published since it was cut.
        // A tenant taking a zone that had to be converted wants the image of
        // the projection that converted it: the face AND that zone, already
        // across. Anyone else wants the face.
        String wanted = imageWantedBy(spec);
        FaceBringUp.Outcome image = FaceBringUp.from(faceImages, wanted, spec.face(),
                tenantDataSources.get(spec.code()), root,
                name + ".definitions", face.get().name(), face.get().types());
        if (!image.fromImage() && image.worthCutting() && wanted.equals(spec.face())) {
            // The first tenant to want this face cuts it, and pays a few
            // seconds so that it and everyone after it need not pay fifty. A
            // projection's image is cut by the projection once it holds the
            // zone; nobody else is in a position to make one.
            cutTheFaceFor(spec, face.get().name(), image);
            image = FaceBringUp.from(faceImages, wanted, spec.face(),
                    tenantDataSources.get(spec.code()), root,
                    name + ".definitions", face.get().name(), face.get().types());
        }
        if (image.fromImage()) {
            caughtUpOnItsOwnFace(runtime);
            LOG.info("tenant {} {}", spec.code(), image.said());
        } else {
            LOG.info("tenant {} is reading its face through the chain: {}",
                    spec.code(), image.said());
        }
        int carried = 0;
        for (cloud.jengu.dbo.sync.ContentSyncEngine stream : chain) {
            int events;
            do {
                events = stream.syncOnce(500);
                carried += events;
            } while (events > 0);
        }
        runtime.store().shapesChanged();
        LOG.info("tenant {} took its face from {}: image={} events={} in {}ms", spec.code(),
                face.get().name(), image.fromImage(), carried,
                System.currentTimeMillis() - began);
        sayWhatTheVersionCouldNotCarry(spec.code());
    }

    /**
     * The stream, recording what it does in the dependent tenant's own store
     * — so a parked shadow is a card somebody can see rather than a row
     * in a table nothing reads.
     */
    private cloud.jengu.dbo.sync.ContentSyncEngine withRuns(TenantSpec spec,
            cloud.jengu.dbo.sync.ContentSyncEngine engine) {
        ObjectStore store = runStores.get(spec.code());
        return store == null ? engine : engine.withRuns(new cloud.jengu.dbo.work.Runs(store));
    }

    /**
     * The wired streams of one tenant — what it is replicating and what has
     * parked. Ops asks this to see a shadow somebody has to clear; tests ask it
     * to assert that nothing parked at all.
     */
    public java.util.List<cloud.jengu.dbo.sync.ContentSyncEngine> streamsOf(String tenantCode) {
        return syncEngines.getOrDefault(tenantCode, java.util.List.of());
    }

    /**
     * Remove signing keys retired longer ago than any token they signed can
     * still be live.
     *
     * <p>Rotation leaves the old key published so nothing signed a moment
     * before it breaks. That is correct and it is only half: a key that is
     * never removed verifies forever, so a leaked one is never actually
     * retired. This is the other half, on the same hourly beat as the
     * retention sweeps because it is the same kind of work.
     *
     * @return how many keys were removed across all tenants
     */
    public int pruneSigningKeys() {
        int removed = 0;
        for (Map.Entry<String, cloud.jengu.dbo.auth.TenantAuthority> tenant
                : authorities.entrySet()) {
            try {
                removed += tenant.getValue().pruneRetiredKeys();
            } catch (RuntimeException e) {
                // one tenant's failure never stops the others, and the next
                // hour tries again from the same state
                LOG.warn("could not prune retired signing keys for tenant {}",
                        tenant.getKey(), e);
            }
        }
        return removed;
    }

    /**
     * Every tenant's sessions that nobody refreshed while they could be,
     * ended as timed out, so the trail says when each one ended. On the
     * hourly beat: a session's end is read from its run, and an hour late is
     * still the hour its refresh token expired.
     *
     * @return how many sessions were ended across all tenants
     */
    public int lapseSessions() {
        int ended = 0;
        for (Map.Entry<String, cloud.jengu.dbo.auth.TenantAuthority> tenant
                : authorities.entrySet()) {
            try {
                ended += tenant.getValue().lapseSessions();
            } catch (RuntimeException e) {
                LOG.warn("could not end the lapsed sessions of tenant {}", tenant.getKey(), e);
            }
        }
        return ended;
    }

    /** The process a configuration repository's housekeeping is recorded under. */
    static final String HOUSEKEEPING = "dbo.config.housekeeping";

    /** Packs a configuration repository may be kept in before a round compacts them. */
    private static final int PACKS_BEFORE_COLLECTING = 4;

    /**
     * Each tenant's configuration repository compacted, where pushes have left
     * it in more than a few packs, as a run of its own sweep.
     *
     * <p>Every push is a pack, and every read walks them all. Recorded as any
     * of the store's sweeps is, with what it found and what it left, so a
     * repository that keeps growing is a tally somebody can read.
     *
     * @return the packs let go across all tenants
     */
    public int collectConfigurationGarbage() {
        int collected = 0;
        for (String code : java.util.List.copyOf(owners.keySet())) {
            javax.sql.DataSource ds = tenantDataSources.get(code);
            ObjectStore runStore = runStores.get(code);
            if (ds == null || runStore == null
                    || !cloud.jengu.dbo.tenant.git.StoredRepository.exists(ds)) {
                continue;
            }
            try (cloud.jengu.dbo.tenant.git.StoredRepository repository =
                         cloud.jengu.dbo.tenant.git.StoredRepository.open(ds, code)) {
                if (repository.packs() <= PACKS_BEFORE_COLLECTING) {
                    continue;
                }
                cloud.jengu.dbo.work.Runs runs = new cloud.jengu.dbo.work.Runs(runStore);
                cloud.jengu.dbo.work.Runs.Pass pass = runs.pass(runs.sweep(HOUSEKEEPING,
                        "collect", code, java.util.List.of()));
                try {
                    cloud.jengu.dbo.tenant.git.StoredRepository.Collected done =
                            repository.collectGarbage();
                    collected += done.packsBefore() - done.packsAfter();
                    pass.counted("packsBefore", done.packsBefore())
                            .counted("packsAfter", done.packsAfter());
                } catch (java.io.IOException | RuntimeException failed) {
                    pass.item("repository", cloud.jengu.dbo.work.Failure.of(failed),
                            String.valueOf(failed.getMessage()));
                }
                pass.done();
            } catch (java.io.IOException | RuntimeException e) {
                // one tenant's failure never stops the others, and the next
                // round tries again from the same state
                LOG.warn("could not keep the configuration repository for tenant {}", code, e);
            }
        }
        return collected;
    }

    /** How long a place keeps a finished run its tenant has, where its step says nothing. */
    private volatile java.time.Duration finishedRunsKept = java.time.Duration.ofDays(7);

    /** The longest one place's runs are swept for in one round. */
    private static final java.time.Duration FINISHED_RUNS_BUDGET =
            java.time.Duration.ofSeconds(20);

    /**
     * How long a place keeps a run that finished and went home, where the
     * step it is of declares no time of its own.
     */
    public void finishedRunsKept(java.time.Duration kept) {
        this.finishedRunsKept = java.util.Objects.requireNonNull(kept, "kept");
    }

    /**
     * Each place served here lets go of the runs it finished that its tenant
     * holds, once they are older than their step keeps them.
     *
     * @return how many runs went across all of them
     */
    public int letGoOfFinishedRuns() {
        int removed = 0;
        for (String code : places) {
            removed += letGoOfFinishedRuns(code, java.time.Instant.now());
        }
        return removed;
    }

    /**
     * The same for one place, measured to the moment given: a caller asking
     * what a place keeps a week from now need not wait the week.
     *
     * @return how many runs went; none where this node serves no place of
     *         the tenant
     */
    public int letGoOfFinishedRuns(String code, java.time.Instant now) {
        TenantRuntime serving = runtimes.get(code);
        javax.sql.DataSource ds = tenantDataSources.get(code);
        ObjectStore runStore = runStores.get(code);
        if (!places.contains(code) || serving == null || ds == null || runStore == null) {
            return 0;
        }
        Map<String, java.time.Duration> keeps = new java.util.HashMap<>();
        for (TenantSpec.Step step : selfStartingSteps(serving.spec())) {
            if (step.starts() != null) {
                keeps.put(step.code(), step.starts().keep());
            }
        }
        cloud.jengu.dbo.work.Runs runs = new cloud.jengu.dbo.work.Runs(runStore);
        askAboutUnmarkedRuns(code, ds, runs);
        try {
            int removed = FinishedRunsAtAPlace.letGo(ds, runs, keeps, finishedRunsKept, now,
                    FINISHED_RUNS_BUDGET);
            if (removed > 0) {
                LOG.info("finished runs let go: tenant={}, removed={}", code, removed);
            }
            return removed;
        } catch (RuntimeException e) {
            // one place's failure never stops the others, and the next round
            // asks again
            LOG.warn("could not let go of the finished runs of place {}", code, e);
            return 0;
        }
    }

    /** Where each place's asking after its unmarked runs got to, by code; absent from the first. */
    private final Map<String, String> runsAskedThrough = new ConcurrentHashMap<>();

    /**
     * Asks a place's tenant which of the place's finished runs nothing marks
     * it holds, by key, and marks those.
     *
     * <p>A run handed home before runs were marked is held by the tenant and
     * never said to be, so it would stay on the place for good. Asked a page
     * at a time for a bounded time, from where the last round got to, and
     * from the first again once every page has been asked: a run the tenant
     * does not hold yet is asked again, and goes once it does. A tenant away
     * leaves the asking where it was.
     */
    private void askAboutUnmarkedRuns(String code, javax.sql.DataSource ds,
            cloud.jengu.dbo.work.Runs runs) {
        RunsPusher pusher = runsPushers.get(code);
        if (pusher == null) {
            return;
        }
        java.util.Set<String> processes = pusher.processes();
        long until = System.nanoTime() + FINISHED_RUNS_BUDGET.toNanos();
        String through = runsAskedThrough.get(code);
        try {
            do {
                FinishedRunsAtAPlace.Page page = FinishedRunsAtAPlace.unmarked(ds, runs,
                        processes, through, FinishedRunsAtAPlace.AT_ONCE);
                pusher.runsHeld(page.asked());
                through = page.next();
            } while (through != null && System.nanoTime() < until);
        } catch (RuntimeException notAsked) {
            LOG.debug("tenant {}: its tenant was not asked which of its runs it holds: {}",
                    code, notAsked.toString());
        }
        if (through == null) {
            runsAskedThrough.remove(code);
        } else {
            runsAskedThrough.put(code, through);
        }
    }

    /** How long a durable workflow the store finished is kept before it is let go. */
    private volatile java.time.Duration finishedWorkflowsKept = java.time.Duration.ofDays(1);

    /** The longest one substrate's schema is swept for in one round. */
    private static final java.time.Duration FINISHED_WORKFLOWS_BUDGET =
            java.time.Duration.ofSeconds(20);

    /**
     * How long the durable substrate keeps a workflow the store finished:
     * long enough to read back what went wrong, and no longer.
     */
    public void finishedWorkflowsKept(java.time.Duration kept) {
        this.finishedWorkflowsKept = java.util.Objects.requireNonNull(kept, "kept");
    }

    /**
     * Lets go of the durable workflows the store finished longer ago than it
     * keeps them, in every substrate it starts them in: each tenant's own,
     * for its subscriptions and its doors and for its clock, the
     * deployment's, and each fleet step's.
     *
     * <p>The substrate keeps every one for good otherwise, with all it
     * recorded: on a place a month old that was twenty-five of its thirty-one
     * gigabytes. One substrate failing is that substrate's, and each is swept
     * for a bounded time, so a backlog drains over several rounds.
     *
     * @return how many were let go across all of them
     */
    public long letGoOfFinishedWorkflows() {
        java.time.Instant endedBefore = java.time.Instant.now().minus(finishedWorkflowsKept);
        Map<String, javax.sql.DataSource> substrates = new java.util.LinkedHashMap<>();
        tenantDataSources.forEach((code, ds) -> substrates.put("tenant " + code, ds));
        javax.sql.DataSource deployment = substrate;
        if (deployment != null) {
            substrates.put("the deployment", deployment);
        }
        stepSubstrates.forEach((step, ds) -> substrates.putIfAbsent("step " + step, ds));
        java.util.Set<javax.sql.DataSource> swept = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<>());
        long removed = 0;
        for (Map.Entry<String, javax.sql.DataSource> held : substrates.entrySet()) {
            if (!swept.add(held.getValue())) {
                continue;
            }
            for (String schema : java.util.List.of("dbos",
                    cloud.jengu.dbo.stream.DbosStepScheduler.SCHEMA)) {
                try {
                    int let = cloud.jengu.dbo.stream.FinishedWorkflows.letGo(held.getValue(),
                            schema, endedBefore, FINISHED_WORKFLOWS_BUDGET);
                    removed += let;
                    if (let > 0) {
                        LOG.info("finished workflows let go: substrate={}, schema={}, removed={}",
                                held.getKey(), schema, let);
                    }
                } catch (RuntimeException e) {
                    // one substrate's failure never stops the others, and the
                    // next round asks again
                    LOG.warn("could not let go of the finished workflows of {} in {}",
                            held.getKey(), schema, e);
                }
            }
        }
        return removed;
    }

    /** The most work-feed events one tenant lets go of in one round. */
    private static final long PRUNED_PER_ROUND = 1_000_000;

    /** How long a reader may stand still before a round says it holds the work feed back. */
    private static final java.time.Duration HELD_TOO_LONG = java.time.Duration.ofDays(7);

    /**
     * Each tenant lets go of the work-feed events every reader has read past.
     *
     * <p>The work feed is the store's own work as much as anybody's, and kept
     * whole it grows with everything ever done there: a busy place held
     * fourteen million events of it, most of them its sync streams' runs.
     * The readers are the feed's named consumers and each replication lane,
     * which keeps its cursor on its own record.
     *
     * <p>A reader that stopped holds the feed where it stopped, and a round
     * says so once it has stood still a week, naming it, so whoever knows it
     * is gone can drop it at the tenant's maintenance door.
     *
     * @return how many events were let go across all tenants
     */
    public long pruneWorkFeeds() {
        long removed = 0;
        for (Map.Entry<String, TenantRuntime> tenant : runtimes.entrySet()) {
            String code = tenant.getKey();
            javax.sql.DataSource ds = tenantDataSources.get(code);
            if (ds == null) {
                continue;
            }
            try {
                java.util.List<PgChangeFeed.Reader> lanes = new java.util.ArrayList<>();
                for (cloud.jengu.dbo.sync.Lanes.Reading lane
                        : tenant.getValue().replication().holdingTheWorkFeed()) {
                    lanes.add(new PgChangeFeed.Reader("lane to " + lane.peer(), lane.cursor(),
                            lane.since()));
                }
                PgChangeFeed.Pruned pruned = new PgChangeFeed(ds,
                        cloud.jengu.dbo.work.WorkModel.DOMAIN).prune(lanes, PRUNED_PER_ROUND);
                removed += pruned.removed();
                if (pruned.removed() > 0) {
                    LOG.info("work feed pruned: tenant={}, removed={}", code, pruned.removed());
                }
                PgChangeFeed.Reader held = pruned.heldBy();
                if (held != null && held.since() != null && held.since().isBefore(
                        java.time.Instant.now().minus(HELD_TOO_LONG))) {
                    LOG.info("work feed held back: tenant={}, reader={}, unmoved since={}",
                            code, held.name(), held.since());
                }
            } catch (RuntimeException e) {
                // one tenant's failure never stops the others, and the next
                // round tries again from the same state
                LOG.warn("could not prune the work feed for tenant {}", code, e);
            }
        }
        return removed;
    }

    /**
     * Removes what each tenant served here keeps past its retention: records
     * past their type's ceiling, and content past its kind's window — a
     * place's own window where this node serves a place of the tenant.
     *
     * <p>The reconciler calls it hourly; one tenant's sweep failing is that
     * tenant's, and the others are swept.
     *
     * @return how much was removed this round
     */
    public int retentionRound() {
        int removed = 0;
        java.util.Set<String> codes = new java.util.LinkedHashSet<>(sweeps.keySet());
        codes.addAll(runtimes.keySet());
        for (String code : codes) {
            removed += retentionRound(code);
        }
        return removed;
    }

    /** How many versions a round lets go of that a type keeping its current value alone should never have kept. */
    static final int FORGET_AT_ONCE = 200_000;

    /**
     * The same for one tenant, which a caller waiting on one tenant's
     * retention runs rather than sweeping every tenant here.
     *
     * @return how much was removed; nothing where the tenant keeps nothing by
     *         retention
     */
    public int retentionRound(String code) {
        int forgotten = 0;
        TenantRuntime runtime = runtimes.get(code);
        if (runtime != null) {
            try {
                forgotten = runtime.engine().forgetHistoryNotKept(FORGET_AT_ONCE);
                if (forgotten > 0) {
                    LOG.info("tenant {}: let go of {} versions its current-only types should never have kept",
                            code, forgotten);
                }
            } catch (RuntimeException failed) {
                LOG.warn("tenant {}: could not let go of history its current-only types keep: {}", code,
                        failed.toString());
            }
        }
        for (cloud.jengu.dbo.policy.HandOff handOff : auditHandOffs.getOrDefault(code, java.util.List.of())) {
            String kind = handOff.kind().name().toLowerCase(java.util.Locale.ROOT);
            // A round is a span of the tenant's: what handing off costs its database is read, not guessed.
            try (cloud.jengu.dbo.telemetry.Span span = telemetry().span("dbo.tenant.hand-off",
                    cloud.jengu.dbo.telemetry.Labels.of(cloud.jengu.dbo.telemetry.Label.TENANT, code)
                            .and(cloud.jengu.dbo.telemetry.Label.KIND, kind))) {
                try {
                    cloud.jengu.dbo.policy.HandOff.Round round = handOff.round(java.time.Instant.now());
                    if (!round.handedOff().isEmpty() || round.letGo() > 0 || !round.expired().isEmpty()) {
                        LOG.info("tenant {}: its {} handed off {}, let go {}, archive files let go {}", code,
                                kind, round.handedOff(), round.letGo(), round.expired());
                        span.ended("handed off");
                    } else {
                        span.ended("nothing due");
                    }
                } catch (RuntimeException failed) {
                    span.failed("failed");
                    // An archive that is away stops the letting go and loses nothing; the next round tries again.
                    LOG.warn("tenant {}: its {} could not be handed off: {}", code, kind, failed.toString());
                }
            }
        }
        cloud.jengu.dbo.policy.RetentionSweep sweep = sweeps.get(code);
        if (sweep == null) {
            return forgotten;
        }
        try {
            int removed = sweep.sweepOnce();
            lastSwept.put(code, java.time.Instant.now());
            return removed + forgotten;
        } catch (RuntimeException failed) {
            LOG.warn("tenant {}: its retention sweep failed: {}", code, failed.toString());
            return 0;
        }
    }

    /**
     * One round of watching each tenant's own change feed for profiles that
     * arrived without this facade's knowledge.
     *
     * <p>A write THROUGH the facade rebuilds that tenant's validation view at
     * the write, and always did. A profile that reaches the engine another way
     * — replicated from a zone, restored from an archive, written by a lane —
     * left the view holding the shapes it had at bring-up, so a tenant could be
     * given a profile and go on validating as though it had not been.
     *
     * <p>The tenant's own feed is the answer because it records every write
     * whatever made it: watching the store rather than the writers is what
     * makes this cover the paths nobody has thought of yet, including the ones
     * added later.
     *
     * <p>One durable consumer per tenant, so an interrupted round resumes
     * rather than replaying, and a rebuild is driven by the event rather than
     * by a clock. Reading the tenant's own feed here does not disturb any other
     * consumer: cursors are per consumer name.
     *
     * <p>The first round for a tenant reads its feed from the beginning, which
     * costs one pass over its history and usually one redundant rebuild. The
     * cheaper alternative — start the consumer at the head, since bring-up
     * already read the profiles out of the store — has a gap in it: a profile
     * written between that read and the consumer's first round would be behind
     * the head and never seen. A one-time pass is the price of not having a
     * window where a profile can be missed permanently.
     *
     * @return how many tenants rebuilt their view this round
     */
    public int shapesRound() {
        int rebuilt = 0;
        for (TenantRuntime runtime : runtimes.values()) {
            if (closing) {
                // The feed keeps its place, so what is left is read on the
                // next node's first round rather than through a pool this one
                // is closing.
                break;
            }
            String consumer = shapesConsumer(runtime.spec().code());
            try {
                boolean moved = false;
                boolean searchMoved = false;
                cloud.jengu.dbo.core.api.feed.FeedChunk<
                        cloud.jengu.dbo.core.api.feed.FeedItem> chunk;
                // Drained rather than sampled: the interesting item is not
                // necessarily in the first chunk of a busy tenant, and leaving
                // it behind would defer the rebuild by a round each time.
                while (!closing
                        && !(chunk = runtime.definitionsFeed().readFor(consumer, 500))
                                .items().isEmpty()) {
                    for (cloud.jengu.dbo.core.api.feed.FeedItem item : chunk.items()) {
                        moved |= "StructureDefinition".equals(item.typeName());
                        searchMoved |= "SearchParameter".equals(item.typeName());
                    }
                    runtime.definitionsFeed().ack(consumer, chunk.nextCursor());
                }
                if (moved) {
                    // Acked before rebuilding, deliberately: a rebuild that
                    // throws is this tenant's broken profile and is reported as
                    // that, not a reason to re-read the same events forever.
                    runtime.store().shapesChanged();
                    rebuilt++;
                    LOG.info("tenant {} rebuilt its validation view: a profile arrived "
                            + "without going through its facade", runtime.spec().code());
                }
                // The same watch, for the same reason: a search parameter
                // reaches a tenant by paths its facade cannot see — replicated
                // from a zone, restored from an archive, applied by a lane —
                // and watching the store covers the ones nobody has thought of
                // yet. What it costs is different, so it is said differently:
                // a reindex is work, and a round that quietly spent four
                // minutes on one is a deployment nobody can account for.
                // The events are acked above, BEFORE this runs, which is
                // right for a broken profile and was wrong for a reindex: a
                // reindex that failed was never re-read, so the index stayed
                // stale behind one warning, and a stale envelope does not make
                // a search slow — it makes it MISS, which reads as nobody
                // here. So the need to reindex is remembered against the
                // tenant rather than against the feed, and retried until it
                // takes.
                if (staleIndexes.needsRebuild(runtime.spec().code(), searchMoved)) {
                    long began = System.currentTimeMillis();
                    int reindexed = runtime.store().searchParametersChanged();
                    if (reindexed > 0) {
                        rebuilt++;
                    }
                    if (staleIndexes.cleared(runtime.spec().code())) {
                        LOG.info("tenant {} finished the reindex it could not complete "
                                + "earlier: reindexed={}", runtime.spec().code(), reindexed);
                    } else {
                        LOG.info("tenant {} honoured a search parameter change: "
                                        + "reindexed={} in {}ms", runtime.spec().code(),
                                reindexed, System.currentTimeMillis() - began);
                    }
                }
            } catch (RuntimeException e) {
                // One tenant's broken profile never stops the others.
                //
                // Said once. A reindex that keeps failing is retried every
                // round, and a warning every round for the same cause is how
                // a log stops being read at all — the recovery says so when
                // it comes.
                if (staleIndexes.note(runtime.spec().code())) {
                    LOG.warn("could not refresh validation shapes for tenant {} — its index "
                            + "is stale and the reindex will be retried until it completes",
                            runtime.spec().code(), e);
                }
            }
        }
        return rebuilt;
    }

    /**
     * One sync round over every wired stream (declared changes applied,
     * parked shadows re-attempted, and what is left recorded). The scan loop
     * calls this continuously; tests call it for determinism. Returns events
     * seen.
     */
    public int syncRound() {
        java.util.List<cloud.jengu.dbo.sync.ContentSyncEngine> streams =
                new java.util.ArrayList<>();
        // Only a serving tenant's. A tenant's streams are wired part-way through
        // its bring-up, which then drains its face chain itself and may still
        // fail and be taken back down; a round reading them meanwhile is a
        // second reader of a cursor the bring-up is reading, and work done
        // into a tenant that is about to be unmounted. Its streams join the
        // rounds once it is published, from wherever the bring-up acked.
        syncEngines.forEach((code, wired) -> {
            if (runtimes.containsKey(code)) {
                streams.addAll(wired);
            }
        });
        java.util.concurrent.atomic.AtomicInteger seen =
                new java.util.concurrent.atomic.AtomicInteger();
        // Several at once, and each drained before it gives way. Drained is
        // the right unit — the interesting item is not necessarily in the
        // first chunk — but drained ONE STREAM AT A TIME meant a tenant
        // catching up with a large dependency held every other stream behind
        // it, and, while this shared a thread with the scan, every tenant
        // still coming up as well.
        together(streams, streamsTogether, engine -> {
            if (closing) {
                return;
            }
            try {
                long began = System.currentTimeMillis();
                int carried = 0;
                int events;
                do {
                    events = engine.syncOnce(500);
                    carried += events;
                    seen.addAndGet(events);
                    // A backlog is drained in one round, unless the node is
                    // going down — then the chunk in hand is the last one. The
                    // rest is still on the feed at the acked cursor, which is
                    // what the cursor is for; carrying on would only mean
                    // reading through a pool somebody is closing.
                } while (events > 0 && !closing);
                if (!closing) {
                    readToTheEnd.put(engine.name(), java.time.Instant.now());
                }
                // one recorded round: re-attempt what is parked and say
                // what is left, which is the part a person can act on
                engine.pass(500);
                if (carried > 0) {
                    // Only when it carried something, so this is an account of
                    // work rather than a heartbeat: a line every couple of
                    // seconds saying nothing moved is what people filter out,
                    // including on the round that mattered. What it answers is
                    // the question nobody could answer before — which stream,
                    // how much, how long — because a CodeSystem is rebuilt
                    // from its source's concepts, converted, and taken apart
                    // again into the destination's, and none of that was
                    // visible from outside.
                    LOG.info("stream {} carried events={} in {}ms", engine.name(), carried,
                            System.currentTimeMillis() - began);
                }
                if (unreached.remove(engine.name())) {
                    LOG.info("stream {} reaches its upstream again", engine.name());
                }
            } catch (RuntimeException e) {
                // one stream's failure never blocks the others; the
                // next round retries from the acked cursor
                if (unreachable(e)) {
                    // An upstream across a network is away for hours, and a
                    // line every round would bury the one that said so. Said
                    // when it goes, and again when it comes back.
                    if (unreached.add(engine.name())) {
                        LOG.warn("stream {} cannot reach its upstream ({}); serving what it "
                                + "holds and retrying from the acked cursor", engine.name(),
                                e.getMessage());
                    }
                } else {
                    LOG.warn("sync round failed for one stream; retrying from the "
                            + "acked cursor next round", e);
                }
            }
        });
        // Each place's own trail, up the link it reads through. What is not
        // taken waits in the place's own trail, and the tenant says where to
        // hand on from.
        // And each place's work: the runs it performed and what they
        // produced, which wait here while the link is down and go, once,
        // when it is back.
        runsPushers.forEach((code, pusher) -> {
            if (closing || !runtimes.containsKey(code)) {
                return;
            }
            String name = "runs." + code;
            try {
                int handed = pusher.round();
                if (handed > 0) {
                    LOG.info("place {} handed its tenant items={} of its work", code, handed);
                }
                if (unreached.remove(name)) {
                    LOG.info("place {} hands its work to its tenant again", code);
                }
            } catch (RuntimeException e) {
                if (unreachable(e)) {
                    if (unreached.add(name)) {
                        LOG.warn("place {} cannot hand its work to its tenant ({}); it waits "
                                + "here and goes when the tenant can be reached", code,
                                e.getMessage());
                    }
                } else {
                    LOG.warn("place {} could not hand its work to its tenant this round; it "
                            + "goes again next round", code, e);
                }
            }
            // Work that stays here is not a failure, so nothing above says it:
            // a place handing its trail and none of its work looked healthy.
            // Said when it starts and whenever why changes, never each round.
            String why = pusher.keptHere();
            String was = why.isEmpty() ? keptAtPlaces.remove(code) : keptAtPlaces.put(code, why);
            if (!why.isEmpty() && !why.equals(was)) {
                LOG.warn("place {} keeps work from its tenant: {}", code, why);
            } else if (why.isEmpty() && was != null) {
                LOG.info("place {} keeps none of its work from its tenant now", code);
            }
        });
        trailPushers.forEach((code, pusher) -> {
            if (closing || !runtimes.containsKey(code)) {
                return;
            }
            String name = "trail." + code;
            try {
                int handed = pusher.round();
                if (handed > 0) {
                    LOG.info("place {} handed its tenant entries={} of its trail", code, handed);
                }
                if (unreached.remove(name)) {
                    LOG.info("place {} hands its trail to its tenant again", code);
                }
            } catch (RuntimeException e) {
                if (unreachable(e)) {
                    if (unreached.add(name)) {
                        LOG.warn("place {} cannot hand its trail to its tenant ({}); it waits "
                                + "here and goes when the tenant can be reached", code,
                                e.getMessage());
                    }
                } else {
                    LOG.warn("place {} could not hand its trail to its tenant; retrying next "
                            + "round", code, e);
                }
            }
        });
        // What arrived may be a place's authorisation from its origin.
        tellWhatStands();
        return seen.get();
    }

    /**
     * §14: under PDI the engine is the isolation decorator — identifying
     * elements encrypted in place per person, identity vault-side. The
     * working key derives from the authority KEK (machinery custody); PDI
     * therefore requires the authority to be configured.
     */
    private ObjectStore pdiWrapped(TenantSpec spec,
            TenantDatabaseProvisioner.TenantDatabase db,
            java.util.List<cloud.jengu.dbo.core.api.TypeRegistration> registrations,
            cloud.jengu.dbo.core.face.DomainFace face) {
        if (!spec.pdi()) {
            return new PgObjectStore(db.dataSource(), registrations);
        }
        if (authorityConfig == null) {
            throw new IllegalStateException(spec.code()
                    + ": pdi requires the tenant authority, which holds the working key its people's keys are wrapped under");
        }
        cloud.jengu.dbo.pdi.PdiSpec pdiSpec = cloud.jengu.dbo.pdi.PdiSpec.fhir();
        PgObjectStore inner = new PgObjectStore(db.dataSource(),
                cloud.jengu.dbo.pdi.PdiSetup.transform(registrations, pdiSpec));
        // The face's own coarsening, not the absent one. The engine declares
        // THAT an element is generalised; only a face knows a birth date
        // reduces to its year. Built without it, every GENERALISE element
        // silently became a REMOVE — a tenant that asked for a coarse birth
        // date got none at all, and the capability was published all along
        //.
        cloud.jengu.dbo.pdi.PersonVault vault =
                personVault(spec.code(), db.dataSource());
        vaults.put(spec.code(), vault);
        return new cloud.jengu.dbo.pdi.PdiObjectStore(inner, vault,
                pdiSpec,
                face.capability(cloud.jengu.dbo.core.face.Coarsening.class)
                        .orElse(cloud.jengu.dbo.core.face.Coarsening.NONE),
                // Taken from the registrations BEFORE the transform: after it
                // every person type reads INTERNAL with no systems, and the
                // membrane enforcing identity would have nothing to enforce
                // but a guess.
                cloud.jengu.dbo.pdi.PdiSetup.identifiedBy(registrations, pdiSpec));
    }

    /**
     * §15: the policy decorator is OUTERMOST (audit sees interactions after
     * authorization, never content); the AuditEntry model joins the engine's
     * registrations so entries are regular records in the tenant's store;
     * retention sweeps at bring-up (a restored pre-sweep archive comes up
     * already swept) and periodically from the scan loop.
     */
    private cloud.jengu.dbo.policy.PolicyObjectStore policyWrapped(TenantSpec spec,
            TenantDatabaseProvisioner.TenantDatabase db,
            java.util.List<cloud.jengu.dbo.core.api.TypeRegistration> registrations,
            String domain, cloud.jengu.dbo.core.face.DomainFace face) {
        java.util.List<cloud.jengu.dbo.core.api.TypeRegistration> all =
                new java.util.ArrayList<>(registrations);
        all.addAll(cloud.jengu.dbo.policy.AuditModel.registrations());
        // Runs join them for the same reason audit entries do: what this
        // deployment did about a tenant belongs in that tenant's own store,
        // queryable and versioned and dropped with it.
        all.addAll(cloud.jengu.dbo.work.WorkModel.registrations());
        // What this deployment was told to serve. Registered for every
        // tenant because which one manages the others is decided after
        // they are built, and a type registered for the wrong tenant is a
        // surface that answers nothing.
        all.addAll(TenantDeclarationModel.registrations());
        // What each file of an owner's configuration applied, so a source
        // withdraws what it stopped declaring and nothing anybody else wrote.
        all.addAll(ConfigFiles.registrations());
        // What a tenant authorised of its register, at its own door.
        // At a place it is its origin's, copied here and read-only.
        all.addAll(RegisterAuthorisations.registrations(places.contains(spec.code())));
        // And the replication lane's own bookkeeping: where each peer
        // has reached, and what arrived for which work. Same argument again —
        // a lane's state is this tenant's, dropped when the tenant is. Without
        // these the surface comes up and the first verb fails on a type
        // nobody registered, which is a tenant that looks served and is not.
        all.addAll(cloud.jengu.dbo.sync.LaneModel.registrations());
        all.addAll(cloud.jengu.dbo.sync.PlacementModel.registrations());
        // And what a connected worker reports about the things behind it
        //. Same argument a third time: a lane's state, a placement and
        // a trackable are all this tenant's records, dropped when it is.
        all.addAll(cloud.jengu.dbo.work.TrackableModel.registrations());
        // And what this tenant decided about who somebody is. Same argument
        // once more: an adjudication, a binding and an anonymity declaration
        // are records about the tenant's own people, so they belong in the
        // tenant's own store rather than in the authority's — which is where
        // the whole identity model had been registered, leaving a door that
        // could be mounted, guarded and correct while the first verb failed on
        // a type nobody had registered.
        all.addAll(cloud.jengu.dbo.auth.IdentityModel.identificationRegistrations());
        // Checked rather than assumed: a database this store did not
        // provision was pinned by nobody, and a managed server may let this
        // role read the setting and not change it. An isolated tenant does
        // not come up on a database that would write its people to a log;
        // any other is told, once, at bring-up.
        LogDiscipline.leak(db.dataSource()).ifPresent(why -> {
            if (spec.pdi()) {
                throw new IllegalStateException(spec.code() + ": its database would log "
                        + "personal data in the clear — " + why + ". Pin "
                        + "log_parameter_max_length and log_parameter_max_length_on_error "
                        + "to 0 on it before bringing an isolated tenant up.");
            }
            LOG.warn("tenant {}: its database would log statement parameters, and a slow "
                    + "write carries identifying data — {}", spec.code(), why);
        });
        ObjectStore engine = pdiWrapped(spec, db, all, face);
        // Runs go to the engine rather than through the policy decorator, and
        // everything that records them for this tenant uses the same one.
        runStores.put(spec.code(), engine);
        cloud.jengu.dbo.policy.PolicyObjectStore policyStore =
                new cloud.jengu.dbo.policy.PolicyObjectStore(engine, policiesOf(spec));
        // Handed off where the tenant keeps its work, never on a place: a place hands its trail and runs home,
        // and the tenant archives them.
        java.util.List<cloud.jengu.dbo.policy.HandOff> handOffs = new java.util.ArrayList<>();
        if (!places.contains(spec.code()) && spec.policies().auditArchive() != null) {
            handOffs.add(new cloud.jengu.dbo.policy.HandOff(db.dataSource(), spec.code(),
                    spec.policies().auditArchive(), policyStore));
        }
        if (!places.contains(spec.code()) && spec.policies().runArchive() != null) {
            handOffs.add(new cloud.jengu.dbo.policy.HandOff(db.dataSource(), spec.code(),
                    spec.policies().runArchive(), policyStore, cloud.jengu.dbo.policy.HandOff.Kind.RUNS,
                    () -> new cloud.jengu.dbo.work.Runs(engine).namedByOpenWork()));
        }
        if (handOffs.isEmpty()) {
            auditHandOffs.remove(spec.code());
        } else {
            auditHandOffs.put(spec.code(), handOffs);
        }
        if (!spec.policies().retention().isEmpty() || !spec.policies().content().isEmpty()) {
            cloud.jengu.dbo.policy.RetentionSweep sweep = new cloud.jengu.dbo.policy.RetentionSweep(
                    db.dataSource(), domain, spec.policies(), policyStore,
                    // an audit entry per checkpoint would record the runtime
                    // interacting with its own bookkeeping, doubling the writes
                    // to say nothing about a caller
                    new cloud.jengu.dbo.work.Runs(engine),
                    // A place keeps content for its own window, not its tenant's.
                    places.contains(spec.code()),
                    // Made just above where the tenant is behind the membrane.
                    vaults.get(spec.code()) == null ? null
                            : vaults.get(spec.code())::destroyWindowsBefore);
            sweep.sweepOnce();
            sweeps.put(spec.code(), sweep);
        }
        return policyStore;
    }

    private static FhirHttpServer withPolicyNote(FhirHttpServer server, TenantSpec spec) {
        server.policyNote = spec.policies().describe();
        return server;
    }

    private FhirHttpServer withAuditSurface(FhirHttpServer server,
            cloud.jengu.dbo.core.face.DomainFace face, ObjectStore engine) {
        if (engine instanceof cloud.jengu.dbo.policy.PolicyObjectStore policyStore) {
            // the face renders it; the surface only decides which records
            // answer the query and what a posted document records
            server.auditSurface = new cloud.jengu.dbo.rest.AuditProjection(
                    policyStore, policyStore, face);
        }
        if (face.capability(cloud.jengu.dbo.core.face.RecordProjection.class).isPresent()) {
            // The run's face: authored on the store surface under the
            // tenant's write authority, against the composed step catalogue
            // — installed modules plus what participants introduced here.
            cloud.jengu.dbo.core.process.Steps composed =
                    new cloud.jengu.dbo.work.Introductions(engine, steps).composedWith();
            server.workSurface = new WorkProjection(engine,
                    new cloud.jengu.dbo.work.Runs(engine, composed), composed, face);
        }
        return server;
    }

    /**
     * A zone is declared by the tenant that is one.
     *
     * <p>Naming a tenant as your zone is not appointing it. Without this, a
     * one-word typo was load-bearing and silent: a member's file saying
     * {@code "zone": "hogwarts"} built a hub over the hospital's database and
     * made its ceremony the one everybody federates to, and the deployment
     * came up green. Which tenants were zones was answerable only by reading
     * every other spec and taking the union of what they pointed at.
     *
     * <p>Refused only against a tenant this runtime already serves. A name
     * that is nobody yet is a wait rather than a fault — the hub path waits
     * for it already, and a member met before its zone is a normal order of
     * arrival.
     */
    private void theZoneItNamesSaysItIsOne(TenantSpec spec) {
        if (spec.zone() == null) {
            return;
        }
        TenantRuntime named = runtimes.get(spec.zone());
        if (named != null) {
            aZoneIsDeclaredByItself(spec, named.spec());
        }
    }

    /**
     * The rule itself, over two declarations and nothing else, so that what it
     * refuses can be asked without a deployment to ask it of.
     */
    static void aZoneIsDeclaredByItself(TenantSpec member, TenantSpec named) {
        if (named.zoneRoot()) {
            return;
        }
        throw new IllegalArgumentException(member.code() + ": names '" + named.code()
                + "' as its zone, and '" + named.code() + "' does not declare itself one. "
                + "A zone says so in its own file (\"zoneRoot\": true) — otherwise a tenant "
                + "is conscripted into being a jurisdiction by somebody else's file, and no "
                + "file records that it happened.");
    }

    /**
     * §17: the zone's declarations are records in the ZONE tenant. The zone
     * must be up first — a dependent arriving earlier fails bring-up loudly
     * and the scan loop retries. One hub per zone, brokers from records,
     * secrets from custody by broker code.
     */
    private cloud.jengu.dbo.auth.IdentityHub zoneHub(TenantSpec spec) {
        // Not computeIfAbsent: building a hub reads a store, fetches secrets
        // and mounts a context, and doing that inside a mapping function holds
        // the map's bin for its whole duration. Sequentially that is invisible.
        // With several tenants coming up at once it serialises every tenant of
        // one zone behind the first — which is exactly the deployment shape
        // that has two dozen of them — and a mapping function that reaches
        // back into the same map would deadlock outright.
        cloud.jengu.dbo.auth.IdentityHub known = zoneHubs.get(spec.zone());
        if (known != null) {
            return known;
        }
        synchronized (zoneHubs) {
            cloud.jengu.dbo.auth.IdentityHub sinceWeWaited = zoneHubs.get(spec.zone());
            if (sinceWeWaited != null) {
                return sinceWeWaited;
            }
            cloud.jengu.dbo.auth.IdentityHub built = buildZoneHub(spec);
            zoneHubs.put(spec.zone(), built);
            return built;
        }
    }

    private cloud.jengu.dbo.auth.IdentityHub buildZoneHub(TenantSpec spec) {
        return ((java.util.function.Function<String, cloud.jengu.dbo.auth.IdentityHub>) zone -> {
            javax.sql.DataSource zoneDs = tenantDataSources.get(zone);
            if (zoneDs == null) {
                throw new UpstreamNotReady(spec.code(), zone);
            }
            cloud.jengu.dbo.core.api.ObjectStore zoneStore =
                    new PgObjectStore(zoneDs, cloud.jengu.dbo.auth.ZoneModel.registrations());
            java.util.Map<String, cloud.jengu.dbo.auth.IdentityHub.Upstream> upstreams =
                    new java.util.LinkedHashMap<>();
            String defaultBroker = null;
            for (cloud.jengu.dbo.core.api.StoredObject record : zoneStore.select(
                    cloud.jengu.dbo.core.api.Criteria.of("ZoneBroker"))) {
                cloud.jengu.dbo.auth.ZoneModel.Broker broker =
                        cloud.jengu.dbo.auth.ZoneModel.Broker.parse(record.payload());
                String secret = authorityConfig.brokerSecrets().get(broker.code());
                if (secret == null) {
                    throw new IllegalStateException("zone '" + zone + "' broker '"
                            + broker.code() + "': no secret in custody");
                }
                upstreams.put(broker.code(), new cloud.jengu.dbo.auth.IdentityHub.Upstream(
                        broker.issuer(), broker.clientId(), secret, broker.subjectStripPrefix()));
                if (defaultBroker == null) {
                    defaultBroker = broker.code();
                }
            }
            String hubBase0 = authorityConfig.issuerBase() != null
                    ? authorityConfig.issuerBase() : "http://" + host + ":" + port();
            if (upstreams.isEmpty()) {
                // A zone is a tenant, and every tenant carries an authority.
                // So a zone that names no broker is not misconfigured: it is
                // its own, and the ceremony its members federate to is the one
                // it already runs.
                //
                // This used to refuse the tenant instead — which made
                // declaring a zone for the reasons a zone is usually declared,
                // its rules and its terminology, depend on having first
                // configured an external identity provider for people who may
                // never log in. A deployment that federates nowhere else was
                // not expressible, though it is the ordinary case for a single
                // organisation and the only one a self-contained deployment
                // can be.
                cloud.jengu.dbo.auth.TenantAuthority zoneAuthority = authorities.get(zone);
                if (zoneAuthority == null) {
                    // The same shape as any upstream that has not arrived:
                    // expected on the way up, answered by the next scan, and
                    // not a fault anybody has to act on.
                    throw new UpstreamNotReady(spec.code(), zone);
                }
                // The hub is a relying party of the zone, so it is registered
                // as one: its callback is the only redirect it may return to,
                // named here rather than left open, because a broker that will
                // send a code anywhere is not a broker.
                String hubClient = "zone-" + zone + "-hub";
                String hubSecret = zoneHubSecrets.computeIfAbsent(zone,
                        ignored -> java.util.UUID.randomUUID().toString());
                zoneAuthority.ensureClient(hubClient, hubSecret,
                        java.util.List.of("user/*.read"), "confidential",
                        java.util.List.of(hubBase0 + "/z/" + zone + "/hub/callback"));
                upstreams.put(zone, new cloud.jengu.dbo.auth.IdentityHub.Upstream(
                        hubBase0 + "/t/" + zone + "/oidc", hubClient, hubSecret, null));
                defaultBroker = zone;
            }
            String subjectSystem = zoneSubjectSystem(zoneStore);
            String hubBase = hubBase0;
            String path = "/z/" + zone + "/hub";
            cloud.jengu.dbo.auth.IdentityHub hub = new cloud.jengu.dbo.auth.IdentityHub(
                    upstreams, defaultBroker, subjectSystem, hubBase, path, 28_800);
            sharedServer.createContext(path, hub);
            return hub;
        }).apply(spec.zone());
    }

    /** §17.1: the subject-resolution system comes from the zone's declared domains. */
    private String zoneSubjectSystem(cloud.jengu.dbo.core.api.ObjectStore zoneStore) {
        return zoneStore.getByIdentifier("ZoneIdentifierDomain",
                        java.util.List.of(new cloud.jengu.dbo.core.api.Identifier(
                                cloud.jengu.dbo.auth.ZoneModel.IDENTIFIER_USE_SYSTEM,
                                cloud.jengu.dbo.auth.ZoneModel.USE_PERSON_PRIMARY))).stream()
                .findFirst()
                // Asked of the model that writes these records rather than
                // matched out of the text here: the domain knows its own
                // shape, and a record naming no system falls back to the
                // configured one instead of answering with itself.
                .flatMap(record ->
                        cloud.jengu.dbo.auth.ZoneModel.identifierDomainSystem(record.payload()))
                .orElse(authorityConfig.subjectSystem());
    }

    /**
     * Whether this failure came from the database rather than from a refusal.
     *
     * <p>Both halves are needed and neither alone is enough. A pool that is
     * closed NOW says nothing about why this failed: a tenant that genuinely
     * could not come up is released afterwards like any other, so its pool is
     * closed too by the next pass — and suppressing on that alone made a real
     * refusal say why once and stay silent for ever after, which is worse than
     * the noise it was meant to remove. So the failure must also BE a database
     * failure: a refusal for a chain that carries no code systems, or a face
     * nothing provides, carries no SQLException and is nobody's shutdown.
     */
    private static boolean failedOnStorage(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLException) {
                return true;
            }
            if (cause.getCause() == cause) {
                return false;
            }
        }
        return false;
    }

    /**
     * Whether this tenant's pool has been closed under us.
     *
     * <p>Asked of the pool rather than read out of the failure's message: a
     * message is somebody else's wording and changes with their next release,
     * while a closed pool is the fact itself. A provisioner whose data source
     * cannot answer gets the old behaviour, which is the safe direction — a
     * real bring-up failure reported as one.
     */
    private static boolean storageIsGone(javax.sql.DataSource source) {
        return source instanceof com.zaxxer.hikari.HikariDataSource pool && pool.isClosed();
    }

    private void takeDown(String code, String because) {
        // Stop reading it, and leave its cursor where it is. A tenant coming
        // back reads on from what it had offered rather than from the top,
        // which is the same property every other durable consumer here has.
        cloud.jengu.dbo.stream.StepJoiner following = joiner;
        if (following != null) {
            following.unfollow(code);
        }
        TenantRuntime runtime = runtimes.remove(code);
        // Goes with the runtime: a tenant that is not served has no keys for
        // the sweep to prune, and holding its authority would keep the whole
        // object alive for a tenant nobody can reach.
        authorities.remove(code);
        if (runtime == null) {
            return;
        }
        // Retraction, not erasure: the tenant stops being served and its
        // database stays. Deprovision is the destructive one and says so
        // separately.
        LOG.info("tenant down: code={} reason={}", code,
                because == null ? "shutdown" : because);
        if (because != null) {
            // Shutdown is not a retraction: the deployment stopping is not a
            // decision about any tenant, and recording one per tenant every
            // time the process ends would bury the retractions that were.
            recordRetraction(code, because);
        }
        listener.tenantDown(code);
        standings.remove(code);
        redeclared.remove(code);
        unmount(code, runtime);
    }

    /**
     * Everything a bring-up mounted, removed — the surfaces, the door, the
     * pool. Shared by retraction and by a bring-up that threw half-way, which
     * is the point: an inline second list of removals is how erasure came to
     * be left mounted after its tenant was gone.
     *
     * <p>It says nothing and records nothing. Whether this is a retraction
     * somebody has to know about or a failure being cleaned up after is the
     * caller's to say.
     */
    private void unmount(String code, TenantRuntime runtime) {
        if (runtime != null) {
            runtime.endpoint().close();
        }
        sweeps.remove(code);
        syncEngines.remove(code);
        owed.remove(code);
        String adminPath = maintenanceContexts.remove(code);
        if (adminPath != null) {
            sharedServer.removeContext(adminPath);
        }
        String registerPath = registerContexts.remove(code);
        if (registerPath != null) {
            sharedServer.removeContext(registerPath);
        }
        owners.remove(code);
        // Past none of its points now: a listener arriving while it is down is
        // not told of it, and one told before is told again when it comes up.
        reachedAt.remove(code);
        workingKeys.remove(code);
        heldElsewhere.remove(code);
        String configurationPath = configurationContexts.remove(code);
        if (configurationPath != null) {
            sharedServer.removeContext(configurationPath);
        }
        String overridesPath = overridesContexts.remove(code);
        if (overridesPath != null) {
            sharedServer.removeContext(overridesPath);
        }
        String repositoryPath = repositoryContexts.remove(code);
        if (repositoryPath != null) {
            sharedServer.removeContext(repositoryPath);
        }
        String blobPath = blobContexts.remove(code);
        if (blobPath != null) {
            sharedServer.removeContext(blobPath);
        }
        String workPath = workContexts.remove(code);
        if (workPath != null) {
            sharedServer.removeContext(workPath);
        }
        java.util.List<String> stepPaths = stepContexts.remove(code);
        if (stepPaths != null) {
            stepPaths.forEach(sharedServer::removeContext);
        }
        // Its own dispatcher thread and its own DBOS connection, so a tenant
        // going away has to stop it: a retracted tenant whose dispatcher kept
        // polling would deliver from a store nobody serves any more.
        java.util.List<AutoCloseable> left = activityCloseables.remove(code);
        if (left != null) {
            for (AutoCloseable dispatching : left) {
                try {
                    dispatching.close();
                } catch (Exception stopping) {
                    LOG.warn("an activity for {} did not stop cleanly", code, stopping);
                }
            }
        }
        laneFactories.remove(code);
        verbServices.remove(code);
        carried.values().forEach(open -> {
            OpenDoor onIt = open.remove(code);
            if (onIt != null) {
                onIt.close();
            }
        });
        doorLooked.remove(code);
        OpenDoor door = doors.remove(code);
        if (door != null) {
            door.close();
            doorsHeld.decrementAndGet();
            sizeSubstrate();
        }
        // After the subscriptions above have been closed, so nothing is left
        // holding a reference to a door that is going: a seam that outlived
        // its tenant would wake somebody on behalf of a tenant nobody serves.
        wakeups.remove(code);
        String replicationPath = replicationContexts.remove(code);
        if (replicationPath != null) {
            sharedServer.removeContext(replicationPath);
        }
        String scimPath = scimContexts.remove(code);
        if (scimPath != null) {
            sharedServer.removeContext(scimPath);
        }
        // Identification and erasure go with the rest. A door left mounted
        // after its tenant is gone is a handle onto a closed pool that still
        // answers, and these two are the ones where that matters most: both
        // act on a person, and both would be answering for a tenant this
        // deployment no longer serves. Erasure had been left behind here.
        String identityPath = identityContexts.remove(code);
        if (identityPath != null) {
            sharedServer.removeContext(identityPath);
        }
        String erasurePath = erasureContexts.remove(code);
        if (erasurePath != null) {
            sharedServer.removeContext(erasurePath);
        }
        String fleetPath = fleetContexts.remove(code);
        if (fleetPath != null) {
            sharedServer.removeContext(fleetPath);
        }
        vaults.remove(code);
        String oidcPath = authorityContexts.remove(code);
        if (oidcPath != null) {
            sharedServer.removeContext(oidcPath);
        }
        provisioner.release(code);
    }

    // --------------------------------------------------- management history

    /** Tenant management as a process: observe, serve, retract, erase. */
    public static final String TENANT_PROCESS = "dbo.tenant.serving";

    /** The sweep: what this deployment is doing about the tenants it was told about. */
    public static final String SERVE_STEP = "serve";

    /** Stopping serving. The tenant's data is untouched. */
    public static final String RETRACT_STEP = "retract";

    /** Removing the data. An operator act, and never a sweep's. */
    public static final String ERASE_STEP = "erase";

    /**
     * Where this deployment's own history goes, or empty when nobody is
     * managing — a mechanic with no management tenant records nothing rather
     * than inventing somewhere to write.
     */
    private Optional<cloud.jengu.dbo.work.Runs> managementRuns() {
        ObjectStore store = managementCode == null ? null : runStores.get(managementCode);
        return Optional.ofNullable(store).map(cloud.jengu.dbo.work.Runs::new);
    }

    /**
     * What this deployment has been told to serve, applied into the managing
     * tenant as records.
     *
     * <p>A declaration was a file on a node's disk and nothing else, so the
     * question "what is this deployment declared to serve" could only be
     * answered by somebody with a shell on the node — and never "what did it
     * say yesterday". The answer belongs where every other answer about this
     * deployment lives.
     *
     * <p>It is the ordinary applier over the ordinary source: an unchanged
     * directory is a read, and a spec that will not parse is a card naming the
     * file rather than a line in a boot log that scrolled past.
     *
     * <p>The serving sweep's rule, kept: a deployment with no managing tenant
     * records nothing and serves exactly as before. Recording what is declared
     * is not a condition of honouring it.
     */
    private cloud.jengu.dbo.sync.ConfigApplication.Outcome recordDeclarations() {
        if (managementCode == null) {
            return cloud.jengu.dbo.sync.ConfigApplication.Outcome.NOTHING;
        }
        ObjectStore management = runStores.get(managementCode);
        if (management == null) {
            return cloud.jengu.dbo.sync.ConfigApplication.Outcome.NOTHING;
        }
        try {
            cloud.jengu.dbo.sync.ConfigApplication applied =
                    new cloud.jengu.dbo.sync.ConfigApplication(management,
                            new cloud.jengu.dbo.work.Runs(management),
                            cloud.jengu.dbo.work.WorkModel.DOMAIN);
            cloud.jengu.dbo.sync.ConfigApplication.Outcome outcome = applied.applyFrom(
                    "deployment", source(), declarationsOf(applied, management));
            trouble.remove(SOURCE_TROUBLE);
            sayWhatWasRefused(outcome);
            return outcome;
        } catch (RuntimeException e) {
            // Same rule as the sweep below: the deployment keeps serving
            // tenants when its own bookkeeping cannot be written. What it must
            // not do is pass quietly — a source nobody can read is the state
            // in which the records stop moving, and an operator reading a
            // ledger that says nothing would conclude they are current.
            trouble.put(SOURCE_TROUBLE, new Trouble(
                    cloud.jengu.dbo.work.Failure.UNREACHABLE, String.valueOf(e)));
            LOG.warn("the declarations could not be read; the tenants already declared are "
                    + "unaffected and the records stand as they were", e);
            throw e;
        }
    }

    /**
     * Says, once, which declarations were refused and why.
     *
     * <p>A refusal is already a card in front of a person, which is the right
     * home for it: somebody has to change the file. What it was not is
     * VISIBLE. A tenant whose spec will not parse never reaches bring-up, so
     * none of the reporting there fires, and the deployment answers what it
     * serves without mentioning the one it could not — six of seven looks
     * exactly like six.
     *
     * <p>The reason exists and is usually precise enough to fix the file from.
     * It was being written to a card and to nowhere an operator was looking.
     *
     * <p>Said once per declaration and reason, on the same suppression the
     * bring-up failures use: a pass runs on every beat, and a refusal repeated
     * every few seconds is how a log stops being read.
     */
    private void sayWhatWasRefused(cloud.jengu.dbo.sync.ConfigApplication.Outcome outcome) {
        for (cloud.jengu.dbo.sync.ConfigApplication.Card card
                : refusals.worthSaying(outcome.cards())) {
            LOG.error("a declaration was refused and this deployment is not serving it: "
                    + "declaration={} reason={} (said again only if the reason changes)",
                    card.declaration(), card.reason());
        }
    }

    /**
     * Applies what is declared, now, and reconciles what this node serves
     * against it — the whole of one pass, on the asker's thread rather than on
     * the next beat of the scan.
     *
     * <p>The same pass the deployment runs on its own. Somebody who has just
     * changed a declaration should not have to guess how long the beat is, and
     * somebody who has just fixed one wants to know whether the fix took.
     */
    public cloud.jengu.dbo.sync.ConfigApplication.Outcome applyDeclarations() {
        scanOnce();
        return lastApplication;
    }

    /** What the last application of the declarations did. */
    private volatile cloud.jengu.dbo.sync.ConfigApplication.Outcome lastApplication =
            cloud.jengu.dbo.sync.ConfigApplication.Outcome.NOTHING;

    /**
     * The ledger's name for "the declarations themselves could not be read".
     * Not a tenant's trouble: every tenant is fine, and what is stale is the
     * question of whether there should be more of them.
     */
    static final String SOURCE_TROUBLE = "source:declarations";

    /**
     * Applying a tenant declaration, and undoing one.
     *
     * <p>This is the one applier that can answer honestly what it holds: every
     * declaration record in the managing tenant's store arrived from the
     * declarations this deployment reads, so one the source has stopped naming
     * really has been withdrawn. A store applier answering the same question
     * about value sets would be counting records the tenant authored itself.
     *
     * <p>Undoing removes the record, and nothing else. Whether the tenant it
     * declared keeps serving is the sweep's decision, made from the
     * declarations themselves — because a record vanishing has one cause here
     * and would have several once anything else can write one.
     */
    private cloud.jengu.dbo.sync.ConfigApplication.Applier declarationsOf(
            cloud.jengu.dbo.sync.ConfigApplication application, ObjectStore management) {
        // Still its own applier now that the ordinary one can answer for
        // projected types, and for the reason that answer is written the way
        // it is: the ordinary one reads a complete source as complete for the
        // whole scope, every projected type of it. This source is a directory
        // of ONE type, so its claim is narrower than that — and a managing
        // tenant holding any other projected type would otherwise have it
        // withdrawn by a read that was never about it.
        return new cloud.jengu.dbo.sync.ConfigApplication.Applier() {

            @Override
            public cloud.jengu.dbo.sync.ConfigApplication.Applier.Verdict apply(
                    cloud.jengu.dbo.sync.ConfigApplication.Declared declared) {
                return application.intoTheStore(declared);
            }

            @Override
            public java.util.List<cloud.jengu.dbo.core.api.Identifier> held(String scope) {
                java.util.List<cloud.jengu.dbo.core.api.Identifier> names =
                        new java.util.ArrayList<>();
                for (cloud.jengu.dbo.core.api.StoredObject record : management.select(
                        cloud.jengu.dbo.core.api.Criteria.of(TenantDeclarationModel.TYPE))) {
                    names.add(TenantDeclarationModel.of(TenantSpec.parse(new String(
                            record.payload(), java.nio.charset.StandardCharsets.UTF_8)).code()));
                }
                return names;
            }

            @Override
            public void withdraw(String scope, cloud.jengu.dbo.core.api.Identifier identity) {
                for (cloud.jengu.dbo.core.api.StoredObject record : management.getByIdentifier(
                        TenantDeclarationModel.TYPE, java.util.List.of(identity))) {
                    management.delete(TenantDeclarationModel.TYPE, record.id(),
                            record.versionId(), cloud.jengu.dbo.core.api.Handling.Authority
                                    .CONFIG_LANE);
                }
            }
        };
    }

    /**
     * The serving sweep: one item per tenant that is not serving, in the
     * management tenant's own store.
     *
     * <p>Written from {@link #tenantStates()} rather than from a second walk of
     * the directory — the three states are the same reasoning, and reasoning
     * that arrives twice disagrees with itself eventually. {@code
     * /runtime/tenants} stays deployment-level and keeps answering with the
     * management tenant down; this is the same answer, recorded.
     */
    private void recordServing() {
        managementRuns().ifPresent(runs -> {
            try {
                // Over the work domain and nothing a face claims: what this
                // deployment does about tenants is not clinical work, and
                // rendering it beside clinical work is how it would read as
                // some.
                cloud.jengu.dbo.work.Run sweep = runs.sweep(TENANT_PROCESS, SERVE_STEP,
                        "deployment",
                        java.util.List.of(cloud.jengu.dbo.work.WorkModel.DOMAIN));
                cloud.jengu.dbo.work.Runs.Pass pass = runs.pass(sweep);
                long serving = 0;
                long comingUp = 0;
                long failed = 0;
                long degraded = 0;
                for (TenantState state : tenantStates()) {
                    switch (state.state()) {
                        case SERVING -> serving++;
                        case DEGRADED -> degraded++;
                        case COMING_UP -> comingUp++;
                        case FAILED -> failed++;
                        default -> { }
                    }
                }
                for (Map.Entry<String, Trouble> entry : trouble.entrySet()) {
                    pass.item(entry.getKey(), entry.getValue().failure(),
                            entry.getValue().reason());
                }
                // A file that never parsed has no tenant to be a state of, and
                // is counted where it can be seen rather than nowhere.
                failed += trouble.keySet().stream().filter(key -> key.startsWith("spec:")).count();
                pass.counted("serving", serving)
                        .counted("degraded", degraded)
                        .counted("coming_up", comingUp)
                        .counted("failed", failed)
                        .done();
            } catch (RuntimeException e) {
                // The deployment keeps serving tenants when its own bookkeeping
                // cannot be written: management history is a record of the
                // work, not a condition of it.
                LOG.warn("the serving sweep could not be recorded; tenants are unaffected", e);
            }
        });
    }

    /**
     * A retraction, recorded with who did it — or, when nobody did, with what
     * happened instead.
     *
     * <p>"Who retracted that tenant?" had no answer, because the actor was a
     * process reading a directory. It still is, sometimes, and that is now
     * something the record says rather than something it omits.
     */
    private void recordRetraction(String code, String because) {
        managementRuns().ifPresent(runs -> {
            try {
                cloud.jengu.dbo.work.Run retraction = runs.pipeline(TENANT_PROCESS, RETRACT_STEP,
                        TENANT_PROCESS + "/" + RETRACT_STEP + "/" + code + "/"
                                + java.time.Instant.now(),
                        java.util.List.of(cloud.jengu.dbo.work.WorkModel.DOMAIN));
                // the recorded run, not the one before it: closing the stale
                // handle would write its state back over what was just said
                runs.closed(runs.selected(retraction,
                        cloud.jengu.dbo.work.Scope.organisation(code), actor(), because));
            } catch (RuntimeException e) {
                LOG.warn("a retraction could not be recorded; the tenant is retracted", e);
            }
        });
    }

    /**
     * Whoever is acting, as an executor names itself: a person with a
     * credential in the management tenant, or the scan loop when nobody asked.
     */
    private static cloud.jengu.dbo.work.Executor actor() {
        return new cloud.jengu.dbo.work.Executor(
                cloud.jengu.dbo.core.api.Caller.current(), "1", "cloud.jengu.dbo.tenant",
                cloud.jengu.dbo.work.Scope.BASELINE);
    }

    /**
     * Erasure: the tenant's data is removed.
     *
     * <p>An <b>operator act</b>, and deliberately not reachable from the scan
     * path — nothing in reconciliation calls this, and a spec disappearing
     * retracts serving and touches no data. The two are separate steps because
     * they carry different authority, and one of them cannot be undone.
     */
    public synchronized void erase(String code) {
        erase(code, "erased on request");
    }

    /** The same, with the reason the erasure's run records. */
    public synchronized void erase(String code, String reason) {
        if (code.equals(managementCode)) {
            throw new IllegalArgumentException(
                    "the management tenant holds the record of every erasure, and erasing it "
                            + "would erase the account of what was erased");
        }
        // Its own work finished first: a database dropped under a bring-up
        // still writing its schema would come up serving nothing.
        awaitBringUp(code);
        takeDown(code, "erased by " + cloud.jengu.dbo.core.api.Caller.current());
        managementRuns().ifPresent(runs -> {
            cloud.jengu.dbo.work.Run erasure = runs.pipeline(TENANT_PROCESS, ERASE_STEP,
                    TENANT_PROCESS + "/" + ERASE_STEP + "/" + code + "/" + java.time.Instant.now(),
                    java.util.List.of(cloud.jengu.dbo.work.WorkModel.DOMAIN));
            runs.closed(runs.selected(erasure, cloud.jengu.dbo.work.Scope.organisation(code),
                    actor(), reason));
        });
        provisioner.deprovision(code);
        states.remove(code);
        trouble.remove(code);
        LOG.info("tenant erased: code={} by={}", code, cloud.jengu.dbo.core.api.Caller.current());
    }

    /** Background reconciliation on a virtual thread. */
    public synchronized void start(long pollMillis) {
        if (running) {
            return;
        }
        running = true;
        roundMillis = pollMillis;
        // Two loops, because they wait on different things and neither is the
        // other's business. Bringing a tenant up is somebody else's storage,
        // somebody else's secret, a schema; keeping a stream in step is a
        // backlog that can be an afternoon long. Sharing one thread made each
        // the other's queue: a tenant catching up delayed every bring-up in
        // the deployment, and a bring-up waiting on a secret stopped every
        // stream — both invisibly, because neither is anybody's failure.
        scanner = Thread.ofVirtual().name("dbo-tenant-scanner").start(() -> {
            while (running) {
                try {
                    pass();
                    Thread.sleep(pollMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Throwable e) {
                    // the scan must outlive any single pass's failure —
                    // including Errors (see bring-up above)
                    LOG.warn("a scan failed; the deployment keeps scanning", e);
                }
            }
        });
        // A THIRD, for the same reason there are two. Offering the fleet's
        // work reads every tenant's feed and can be an afternoon behind; a
        // bring-up is somebody else's storage and secret. Sharing the
        // reconciler's thread would have made a tenant that is catching up
        // delay the offering of everything, and a substrate that is slow
        // delay every stream — both invisibly.
        //
        // AND WITHOUT IT NOTHING DRIVES THE JOINER AT ALL. joinOnce was
        // called only by tests, so a run of a fleet step authored in a real
        // deployment sat in its tenant's feed being correct: declared,
        // provisioned, matched by a consumer that was listening, and offered
        // by nothing.
        joining = Thread.ofVirtual().name("dbo-tenant-joiner").start(() -> {
            while (running) {
                try {
                    // ASKED EACH PASS rather than captured: the joiner is
                    // built when the deployment reads its declaration, which
                    // may be after this loop started.
                    cloud.jengu.dbo.stream.StepJoiner offering = joiner;
                    if (offering != null) {
                        offering.joinOnce(100);
                    }
                    Thread.sleep(pollMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Throwable e) {
                    // as above: one pass's failure is not the end of offering
                    LOG.warn("a joining pass failed; the deployment keeps offering", e);
                }
            }
        });
        reconciler = Thread.ofVirtual().name("dbo-tenant-reconciler").start(() -> {
            while (running) {
                try {
                    syncRound();
                    // AFTER the sync round: a replicated profile arrives in
                    // that round, and watching before it would leave the
                    // rebuild a full poll interval behind its own cause.
                    shapesRound();
                    if (System.currentTimeMillis() - lastSweepMillis > RETENTION_EVERY.toMillis()) {
                        lastSweepMillis = System.currentTimeMillis();
                        retentionRound();
                        // The runs steps started themselves, under each
                        // step's own retention, one tenant's failure not
                        // another's.
                        selfStarting.forEach((code, starting) -> {
                            try {
                                starting.letGo();
                            } catch (RuntimeException failed) {
                                LOG.warn("tenant {}: its started runs were not let go",
                                        code, failed);
                            }
                        });
                        // On the same hourly beat: a key retired longer ago
                        // than any token it signed can still be live is gone.
                        // Rotation without this is not rotation.
                        pruneSigningKeys();
                        lapseSessions();
                        pruneWorkFeeds();
                        letGoOfFinishedRuns();
                        letGoOfFinishedWorkflows();
                        collectConfigurationGarbage();
                    }
                    Thread.sleep(pollMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Throwable e) {
                    // the reconciler must outlive any single round's
                    // failure — including Errors (see bring-up above)
                    LOG.warn("reconciliation round failed; the reconciler continues", e);
                }
            }
        });
    }

    @Override
    public synchronized void close() {
        callLines.values().forEach(cloud.jengu.dbo.runner.transport.CallLine::close);
        callLines.clear();
        closing = true;
        running = false;
        // WAITED for, not merely asked to stop. An interrupt ends the sleep
        // between rounds and does nothing to a round already talking to a
        // database, so taking the tenants down straight afterwards closed the
        // pools underneath a round still reading through them — and a shutdown
        // that was working exactly as intended ended in a stack trace per
        // item, per tenant.
        //
        // Nothing was wrong beyond the noise, which is the reason to fix it:
        // a teardown that logs like a crash is where a real crash goes to hide.
        stopped(scanner);
        stopped(reconciler);
        stopped(joining);
        // The tenants' own work, which the beat no longer waits for: a
        // bring-up finishing after the takedown below would mount a tenant
        // nobody closes.
        awaitBringUps();
        // Before the tenants, because a consumer still polling has work in
        // hand to report through a lane into a tenant that is going.
        consumers.values().forEach(consumer -> {
            try {
                consumer.close();
            } catch (RuntimeException letGo) {
                // Shutting down; one that will not close cannot stop the rest.
            }
        });
        consumers.clear();
        for (String code : Set.copyOf(runtimes.keySet())) {
            takeDown(code, null);
        }
        // Only what this runtime bound. A host that handed a server in is
        // serving things of its own on it, and stopping it here would take an
        // application's whole web tier down because a tenant runtime closed.
        // The contexts go with the tenants above; the server stays.
        if (ownsServer) {
            sharedServer.stop(0);
        }
    }

    /**
     * Ends a loop and waits for the round it is in, but not forever.
     *
     * <p>A round that will not end in a few seconds is abandoned, and the
     * pools go anyway: a shutdown that hangs is worse than a shutdown that
     * logs. The wait is what makes the ordinary case quiet, not a guarantee
     * about the extraordinary one.
     */
    private static void stopped(Thread loop) {
        if (loop == null) {
            return;
        }
        // ASKED, then waited for. Interrupting is what made the noise, and it
        // is worth stating because it is the opposite of what it looks like:
        // these loops are virtual threads, and interrupting a virtual thread
        // blocked on socket I/O closes the channel under it. So the interrupt
        // did not end a round early — it broke the connection the round was
        // reading through, mid-query, and the resulting I/O error was reported
        // per item, per tenant, as a pool failure at teardown.
        //
        // The round already knows to stop: it checks on the way round and the
        // feed keeps its place. So this waits for it to notice, and only
        // interrupts if it will not — a shutdown that hangs being worse than
        // one that logs.
        try {
            loop.join(java.time.Duration.ofSeconds(10));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        }
        if (loop.isAlive()) {
            loop.interrupt();
        }
    }

    /**
     * The tenant's declared types, plus the ones the face's vocabulary needs
     * to be fetchable — added only when absent, and canonical because that is
     * what a definition is identified by.
     */
    private static java.util.List<cloud.jengu.dbo.fhir.common.FhirTypeConfig> withVocabularyTypes(
            java.util.List<cloud.jengu.dbo.fhir.common.FhirTypeConfig> declared,
            cloud.jengu.dbo.core.face.DomainFace face) {
        java.util.Set<String> carried = new java.util.LinkedHashSet<>();
        for (String definition : face.capability(
                cloud.jengu.dbo.core.face.RecordProjection.class)
                .map(cloud.jengu.dbo.core.face.RecordProjection::vocabularies)
                .orElse(java.util.List.of())) {
            carried.add(resourceTypeOf(definition));
        }
        java.util.List<cloud.jengu.dbo.fhir.common.FhirTypeConfig> all =
                new java.util.ArrayList<>(declared);
        for (String typeName : carried) {
            if (all.stream().noneMatch(t -> t.typeName().equals(typeName))) {
                all.add(cloud.jengu.dbo.fhir.common.FhirTypeConfig.canonical(typeName));
            }
        }
        return all;
    }

    /**
     * The definitions themselves, written once per tenant. Idempotent by
     * canonical identity — a definition written twice is one record, so a
     * restart costs a conditional write and nothing else.
     */
    /**
     * The face's own vocabulary, applied into the tenant as a recorded pass.
     *
     * <p>This is the empty-state case of applying configuration: a declared
     * set arrives from somewhere that declared it — here, the face itself —
     * and applying it closes when what is here agrees with what was declared.
     * It went through a loop whose whole outcome was a log line, so
     * <i>six declared, four applied, two refused and why</i> could be read
     * only by whoever was tailing the boot, and only then.
     *
     * <p>The writing stays this tenant's own: a CodeSystem has to arrive at
     * the grain concepts are kept in, or the store cannot answer
     * {@code $lookup} for its own definitions even though the document is
     * fetchable.
     */
    private void publishVocabularies(String code, cloud.jengu.dbo.core.api.ObjectStore engine,
            FhirStoreFacade store, FhirTerminology terminology, FhirVersion version) {
        cloud.jengu.dbo.core.face.DomainFace face = version.face();
        // A face with no terminology surface offers no operations — the
        // existing signal for "this face cannot hold concepts natively",
        // rather than a new flag or a caught exception.
        boolean holdsConceptsNatively = !terminology.operations().isEmpty();
        java.util.List<cloud.jengu.dbo.sync.ConfigApplication.Declared> declared =
                new java.util.ArrayList<>();
        for (String definition : face.capability(
                cloud.jengu.dbo.core.face.RecordProjection.class)
                .map(cloud.jengu.dbo.core.face.RecordProjection::vocabularies)
                .orElse(java.util.List.of())) {
            // Named by its canonical url: what somebody looking at the card
            // would search for, and what the definition is identified by.
            declared.add(new cloud.jengu.dbo.sync.ConfigApplication.Declared(
                    resourceTypeOf(definition), canonicalUrlOf(definition),
                    definition.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        cloud.jengu.dbo.sync.ConfigApplication.Applier applier = one ->
                publishOne(engine, store, terminology, holdsConceptsNatively, one);
        // The face is a source like any other: it declares a set, and the set
        // is its own version. What this tenant last agreed with is on its run,
        // so a tenant coming up against a face that has not moved reads one
        // record instead of asking after every definition it already holds.
        // Not complete, deliberately. The face declares what it publishes; it
        // says nothing about what else this tenant holds, and treating a
        // release that dropped a definition as a withdrawal would delete a
        // tenant's vocabulary because somebody rolled a face back.
        cloud.jengu.dbo.sync.ConfigSource source = () ->
                new cloud.jengu.dbo.sync.ConfigSource.Fetch(declared,
                        cloud.jengu.dbo.sync.ConfigSource.markerOf(declared), false);
        ObjectStore runStore = runStores.get(code);
        if (runStore == null) {
            // Nowhere to write the record. The definitions still land: a
            // tenant's vocabulary is not conditional on its bookkeeping.
            declared.forEach(applier::apply);
        } else {
            try {
                new cloud.jengu.dbo.sync.ConfigApplication(engine,
                        new cloud.jengu.dbo.work.Runs(runStore), version.domain())
                        .applyFrom(code, source, applier);
            } catch (RuntimeException unrecorded) {
                // Same rule as the serving sweep: the deployment keeps serving
                // tenants when its own bookkeeping cannot be written. Applying
                // is idempotent — a version already published is a read and
                // nothing else — so the second attempt costs a lookup each.
                LOG.warn("the face's vocabulary is being applied without a record", unrecorded);
                declared.forEach(applier::apply);
            }
        }
        if (!holdsConceptsNatively) {
            // Said out loud rather than left to be discovered: the definitions
            // are fetchable, and a client cannot resolve a code in them. The
            // face's terminology surface is the missing half.
            LOG.warn("face {} holds no terminology natively: its vocabularies are published "
                    + "as documents, so $lookup and $validate-code answer nothing for them",
                    face.name());
        }
    }

    /**
     * One definition, into the tenant. A throw is the pass's card; the one
     * refusal that is not a card is caught here.
     */
    private static cloud.jengu.dbo.sync.ConfigApplication.Applier.Verdict publishOne(
            cloud.jengu.dbo.core.api.ObjectStore engine,
            FhirStoreFacade store, FhirTerminology terminology, boolean holdsConceptsNatively,
            cloud.jengu.dbo.sync.ConfigApplication.Declared declaration) {
        String definition = new String(declaration.payload(),
                java.nio.charset.StandardCharsets.UTF_8);
        try {
            // A CodeSystem goes through INGEST where the face can hold
            // concepts, exactly as a client's would: written the ordinary
            // way it is stored whole and answers nothing, so $lookup and
            // $validate-code cannot resolve dbo's own vocabulary even
            // though the document is fetchable. Ingest is
            // replace-all and cheap for these — six systems of a few
            // codes — so it runs every bring-up rather than being skipped,
            // which also repairs a tenant that stored one whole before.
            if (holdsConceptsNatively && "CodeSystem".equals(declaration.typeName())) {
                // Ingest is replace-all: the shell through the engine and
                // the concepts into the native form. Cheap for one and
                // ~500ms for the set, which is not a price to pay on every
                // boot for definitions that have not moved — so the stored
                // version decides, and it is derived from the vocabulary
                // rather than from dbo's release number.
                if (publishedVersionOf(engine, definition).equals(fieldOf(definition,
                        "\"version\""))) {
                    return cloud.jengu.dbo.sync.ConfigApplication.Applier.Verdict.UNCHANGED;
                }
                terminology.ingestCodeSystem(definition);
                return cloud.jengu.dbo.sync.ConfigApplication.Applier.Verdict.APPLIED;
            }
            // Asked before written. A conditional create is a full
            // validate and a write every time, and a definition that has
            // not changed since the last boot needs neither — measured at
            // ~300ms per bring-up for work already done. The lookup
            // is on canonical identity, which is indexed, so a warm tenant
            // pays one read per definition and nothing else.
            if (!engine.getByIdentifier(declaration.typeName(),
                    java.util.List.of(new cloud.jengu.dbo.core.api.Identifier(
                            cloud.jengu.dbo.core.api.Identifier.CANONICAL_SYSTEM,
                            declaration.name())))
                    .isEmpty()) {
                return cloud.jengu.dbo.sync.ConfigApplication.Applier.Verdict.UNCHANGED;
            }
            // Identity-keyed on the canonical url, so a race between two
            // bring-ups rewrites the same record rather than a second one
            // (REQ-DBO-CORE-IDENTITY-KEYED-CONDITIONALS).
            store.conditionalCreate(definition, java.util.Map.of("url", declaration.name()));
            return cloud.jengu.dbo.sync.ConfigApplication.Applier.Verdict.APPLIED;
        } catch (cloud.jengu.dbo.core.api.HandlingRefusedException refused) {
            // Anticipated, not wrong, and deliberately not a card: on a tenant
            // whose CodeSystem is somebody else's publication, the engine's
            // own vocabulary arrives through the replication lane instead —
            // the source published the same six at ITS bring-up, and the
            // stream delivers them. A card here would open one on every zone
            // dependent's boot, for nobody to act on.
            LOG.info("the face's vocabulary is not this tenant's to write ({}); "
                    + "it arrives from the source tenant through the replication lane",
                    refused.getMessage());
            // Swallowed, so nothing was written and nothing needs writing:
            // unchanged is what the pass should count, not a phantom apply.
            return cloud.jengu.dbo.sync.ConfigApplication.Applier.Verdict.UNCHANGED;
        }
    }

    /** What version of this vocabulary the tenant already holds, or "". */
    private static String publishedVersionOf(cloud.jengu.dbo.core.api.ObjectStore engine,
            String definition) {
        return engine.getByIdentifier(resourceTypeOf(definition),
                        java.util.List.of(new cloud.jengu.dbo.core.api.Identifier(
                                cloud.jengu.dbo.core.api.Identifier.CANONICAL_SYSTEM,
                                canonicalUrlOf(definition))))
                .stream().findFirst()
                .map(stored -> {
                    String json = new String(stored.payload(),
                            java.nio.charset.StandardCharsets.UTF_8);
                    return json.contains("\"version\"") ? fieldOf(json, "\"version\"") : "";
                })
                .orElse("");
    }

    /** The canonical url a definition is identified by. */
    private static String canonicalUrlOf(String definition) {
        String url = fieldOf(definition, "\"url\"");
        // A NamingSystem carries no url in every version — the element does
        // not exist in R4 — and is identified by the namespace it names, which
        // the face claims from its uniqueId. The same value, read the way this
        // layer reads everything else about a definition it was handed.
        return url != null ? url : fieldOf(definition, "\"value\"");
    }

    /** Which resource a definition is, read from the document itself. */
    private static String resourceTypeOf(String definition) {
        return fieldOf(definition, "\"resourceType\"");
    }

    /** One string field, read without a parser: this layer holds documents. */
    private static String fieldOf(String definition, String field) {
        int at = definition.indexOf(field);
        if (at < 0) {
            // Absent, said as absent. Without this the search for the colon
            // starts at 0 and the method returns some other field's value
            // rather than nothing — a wrong answer wearing the shape of a
            // right one.
            return null;
        }
        int colon = definition.indexOf(':', at);
        int open = definition.indexOf('"', colon);
        return definition.substring(open + 1, definition.indexOf('"', open + 1));
    }
}
