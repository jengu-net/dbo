package cloud.jengu.dbo.sync;

import cloud.jengu.dbo.core.api.Domains;
import cloud.jengu.dbo.core.api.IdentityConflictException;
import cloud.jengu.dbo.core.api.ObjectStore;
import cloud.jengu.dbo.core.face.GrainCodec;
import cloud.jengu.dbo.core.api.PayloadConverter;
import cloud.jengu.dbo.core.api.PutRequest;
import cloud.jengu.dbo.core.api.feed.ChangeFeed;
import cloud.jengu.dbo.core.api.feed.ChangeKind;
import cloud.jengu.dbo.core.api.feed.FeedChunk;
import cloud.jengu.dbo.core.api.feed.FeedItem;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * One declared content dependency's stream (§6): source feed → converted,
 * provenance-tagged, read-only copies in the target store.
 *
 * <p>Copies keep the SOURCE object id, so updates and deletes map naturally —
 * and because apply is an ordinary put, copies land in the TARGET's outbox,
 * which is exactly why chains compose hop-by-hop
 * (REQ-DBO-SYNC-DIRECT-UPSTREAM-ONLY: each engine only ever reads its direct
 * upstream).
 *
 * <p>Shadowing is conflict-driven (REQ-DBO-SYNC-LOCAL-SHADOWING): an apply
 * that hits an identity conflict against an object NOT of streamed origin is
 * a local override — the event parks in the shadow table (latest payload
 * kept) and {@link #reconcile()} re-attempts, so deleting the override falls
 * back to the live upstream version.
 *
 * <p>In production the platform plane instantiates these engines (no
 * direct tenant-to-tenant connection); this component is the stream mechanic.
 */
public final class ContentSyncEngine {

    private static final Pattern DOMAIN = Pattern.compile("[a-z][a-z0-9_]{0,31}");

    private final ContentDependency dependency;
    private final ChangeFeed sourceFeed;
    private final ObjectStore targetStore;
    private final DataSource targetDs;
    private final String targetDomain;
    private final String targetPayloadVersion;
    private final GrainCodec sourceGrain;
    private final GrainCodec targetGrain;
    private final String consumer;
    private final Map<String, PayloadConverter> convertersByFrom = new LinkedHashMap<>();
    private volatile cloud.jengu.dbo.work.Runs runs;

    /**
     * One reader of this stream at a time.
     *
     * <p>A stream is one cursor, and a round is read, apply, then ack: two
     * callers in that sequence together read the same chunk from the same
     * position and both apply it. Two callers is the ordinary case, not a
     * misuse — a tenant coming up drains its face chain itself so that it is
     * not published before its structures arrive, while the reconciler's round
     * is already reading every wired stream — and the second apply of a
     * definition nobody held a moment before met the first one's version 1 in
     * the history, rolled its whole chunk back, and with it the bring-up.
     *
     * <p>Per stream and nothing wider: other streams, including the same
     * tenant's, run beside this one, because they read other cursors.
     */
    private final java.util.concurrent.locks.ReentrantLock reading =
            new java.util.concurrent.locks.ReentrantLock();

    public ContentSyncEngine(ContentDependency dependency, ChangeFeed sourceFeed,
            ObjectStore targetStore, DataSource targetDataSource, String targetDomain,
            String targetPayloadVersion, List<PayloadConverter> converters) {
        this(dependency, sourceFeed, targetStore, targetDataSource, targetDomain,
                targetPayloadVersion, converters, null);
    }

    /**
     * The ack cursor lives in the SOURCE feed keyed by consumer — when several
     * dependents declare the same upstream, each needs its own consumer id or
     * they share a cursor and split the event stream between them.
     */
    public ContentSyncEngine(ContentDependency dependency, ChangeFeed sourceFeed,
            ObjectStore targetStore, DataSource targetDataSource, String targetDomain,
            String targetPayloadVersion, List<PayloadConverter> converters, String consumer) {
        this(dependency, sourceFeed, targetStore, targetDataSource, targetDomain,
                targetPayloadVersion, converters, consumer, null, null);
    }

    /**
     * With the grain codecs of both ends
     * (REQ-DBO-SYNC-TERMINOLOGY-GRAIN-SURVIVES).
     *
     * <p>Two, not one: reassembly reads the SOURCE's native form and the
     * destination writes its own. One codec would be one store's, and the
     * dependent would rebuild from concepts it does not hold.
     */
    public ContentSyncEngine(ContentDependency dependency, ChangeFeed sourceFeed,
            ObjectStore targetStore, DataSource targetDataSource, String targetDomain,
            String targetPayloadVersion, List<PayloadConverter> converters, String consumer,
            GrainCodec sourceGrain, GrainCodec targetGrain) {
        this.sourceGrain = sourceGrain;
        this.targetGrain = targetGrain;
        if (!DOMAIN.matcher(targetDomain).matches()) {
            throw new IllegalArgumentException("invalid domain: " + targetDomain);
        }
        this.consumer = consumer;
        this.dependency = dependency;
        this.sourceFeed = sourceFeed;
        this.targetStore = targetStore;
        this.targetDs = targetDataSource;
        this.targetDomain = targetDomain;
        this.targetPayloadVersion = targetPayloadVersion;
        for (PayloadConverter converter : converters) {
            convertersByFrom.put(converter.fromVersion(), converter);
        }
        ensureTables();
    }

    /**
     * Records this stream's rounds as runs in the dependent tenant's store
     *.
     *
     * <p>The run belongs to the <b>dependent</b> — it is their work — with the
     * upstream named rather than parented, because parenthood cannot cross a
     * tenant and a tenant is a legal person.
     *
     * <p>Declared rather than assumed: this component is also the stream
     * mechanic used on its own, and a mechanic with nowhere to write runs is a
     * different thing from one that has forgotten to.
     */
    public ContentSyncEngine withRuns(cloud.jengu.dbo.work.Runs runs) {
        this.runs = runs;
        return this;
    }

    /** What this stream is called wherever runs are read. */
    public static final String PROCESS = "dbo.sync.stream";

    /** Its one step: applying what the upstream published. */
    public static final String STEP = "apply";

    /**
     * One recorded round: read the upstream, re-attempt what is parked, and say
     * what is left.
     *
     * <p>A <b>sweep</b>, because a stream closes when it agrees with its
     * upstream and never when a list runs out. What is still parked after the
     * round is an item held by a person — a local override is shadowing an
     * upstream version, and no amount of retrying decides that — and it closes
     * itself on the pass that stops finding it, so removing the override closes
     * the card without anybody clicking resolved.
     *
     * <p>An unreachable upstream is a <b>retry</b> and nobody's card. A queue
     * that collects "the other tenant was down" stops being read, and then the
     * override that needed a person is in it.
     */
    public cloud.jengu.dbo.work.Run pass(int chunkSize) {
        if (runs == null) {
            throw new IllegalStateException("this stream was not given anywhere to record runs — "
                    + "withRuns(...) is how a mechanic becomes a stream somebody can watch");
        }
        reading.lock();
        try {
            return passHoldingTheStream(chunkSize);
        } finally {
            reading.unlock();
        }
    }

    private cloud.jengu.dbo.work.Run passHoldingTheStream(int chunkSize) {
        cloud.jengu.dbo.work.Run sweep = runs.sweep(PROCESS, STEP, scope(),
                List.of(targetDomain));
        cloud.jengu.dbo.work.Runs.Pass pass = runs.pass(sweep);
        long seen = 0;
        boolean reachable = true;
        try {
            seen = syncOnce(chunkSize);
        } catch (RuntimeException unreachable) {
            reachable = false;
            pass.item("upstream:" + dependency.name(),
                    cloud.jengu.dbo.work.Failure.of(unreachable),
                    String.valueOf(unreachable.getMessage()));
        }
        long applied = reachable ? reconcile() : 0;
        List<ShadowedEvent> parked = shadowedEvents();
        for (ShadowedEvent shadow : parked) {
            pass.item(shadow.typeName() + "/" + shadow.objectId(),
                    cloud.jengu.dbo.work.Failure.RECORD,
                    "a local override shadows the upstream version — remove the override and "
                            + "the upstream version applies again");
        }
        List<DeadLetter> undelivered = deadLetters();
        for (DeadLetter dead : undelivered) {
            pass.item(dead.typeName() + "/" + dead.objectId(),
                    cloud.jengu.dbo.work.Failure.RECORD, dead.reason());
        }
        cloud.jengu.dbo.work.Run done = pass.counted("seen", seen)
                .counted("applied", applied)
                .counted("parked", parked.size())
                .counted("undelivered", undelivered.size())
                .done();
        letGo(done, java.time.Instant.now().minus(KEPT_CLOSED));
        return done;
    }

    /**
     * What this stream's sweep is known by: the dependency it reads, and for a
     * stream into the definitions or the work domain that domain beside it.
     *
     * <p>One sweep per stream, because a pass closes every item it does not
     * find again. A tenant reads one upstream as a stream of records and a
     * stream of definitions; sharing a sweep, the records' pass closed each
     * override the definitions' pass had just raised, and the next round raised
     * it again — a closed item every round for every override, millions within
     * weeks on a place whose configuration overrides its upstream's
     * definitions. The records stream keeps the name the sweep always had, so
     * its trail and the items it already holds stay its own.
     */
    private String scope() {
        return Domains.DEFINITIONS.equals(targetDomain)
                || cloud.jengu.dbo.work.WorkModel.DOMAIN.equals(targetDomain)
                ? dependency.name() + "/" + targetDomain : dependency.name();
    }

    /** How long a sweep keeps an item it closed: long enough to read why it was raised. */
    public static final java.time.Duration KEPT_CLOSED = java.time.Duration.ofDays(1);

    /**
     * How many closed items one pass lets go of at most, so a sweep holding
     * millions drains over many rounds and every round stays short.
     */
    static final int LET_GO_PER_PASS = 5000;

    /**
     * The items this sweep closed before {@code before}, removed, history and
     * all, a bounded number at a time, as the runs a step started itself are
     * removed past what the step keeps. An item kept forever is one row per
     * time something was wrong for a while: a sweep that runs for years would
     * hold every one of them.
     *
     * @return how many went
     */
    public int letGo(cloud.jengu.dbo.work.Run sweep, java.time.Instant before) {
        List<String> over = runs.over(sweep, PROCESS, STEP, before, LET_GO_PER_PASS);
        if (over.isEmpty()) {
            return 0;
        }
        String tables = Domains.tables(cloud.jengu.dbo.work.WorkModel.DOMAIN);
        String history = Domains.historyTables(
                cloud.jengu.dbo.work.WorkModel.DOMAIN);
        try (Connection c = targetDs.getConnection()) {
            c.setAutoCommit(false);
            try {
                for (String sql : List.of(
                        "DELETE FROM %s_history WHERE id = ANY(?::uuid[])".formatted(history),
                        "DELETE FROM %s_identifier WHERE object_id = ANY(?::uuid[])".formatted(tables),
                        "DELETE FROM %s_reference WHERE owner_id = ANY(?::uuid[])".formatted(tables),
                        "DELETE FROM %s_data WHERE id = ANY(?::uuid[])".formatted(tables))) {
                    try (PreparedStatement ps = c.prepareStatement(sql)) {
                        ps.setArray(1, c.createArrayOf("text", over.toArray()));
                        ps.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(consumer() + ": the items its sweep closed could not "
                    + "be let go", e);
        }
        return over.size();
    }

    private String consumer() {
        return consumer != null ? consumer : "sync." + dependency.name();
    }

    /**
     * What this stream is called where somebody is reading about it: the
     * consumer name, which already says which dependency into which tenant.
     * Here so a round can say which stream spent the time rather than that
     * some stream did.
     */
    public String name() {
        return consumer();
    }

    /** The dependency this stream reads, as the tenant declares it. */
    public String dependency() {
        return dependency.name();
    }

    // -------------------------------------------------------------- syncing

    /** The selection this stream last read under, so a widening is noticed. */
    private java.util.Set<String> lastAskedFor;

    /** One sync round: read the upstream feed, apply declared changes, ack. Returns events seen. */
    public int syncOnce(int chunkSize) {
        reading.lock();
        try (cloud.jengu.dbo.core.api.Caller.InRun recorded = underItsRun()) {
            return syncOnceHoldingTheStream(chunkSize);
        } finally {
            reading.unlock();
        }
    }

    /**
     * What this stream applies is applied for its run, so every write it
     * makes in the dependent's trail names the work it was done for. The run
     * is named by its key, which {@link #pass} finds the sweep by: a stream is
     * read between passes as well as in them, and a key needs no write.
     */
    private cloud.jengu.dbo.core.api.Caller.InRun underItsRun() {
        return runs == null ? () -> { }
                : cloud.jengu.dbo.core.api.Caller.writingFor(PROCESS + "/" + STEP + "/" + scope());
    }

    private int syncOnceHoldingTheStream(int chunkSize) {
        // First, whatever the upstream has to say: a stream that now leaves out this store's own
        // records may have nothing more to send, and the echoes it took in before are repaired anyway.
        forgetEchoesOnce();
        // Asked for rather than filtered afterwards. What the upstream sends
        // is what this dependency declared and, where its filter is derived,
        // the canonicals it names — so the work of reading, moving and parsing
        // what nobody wanted is not done at all.
        cloud.jengu.dbo.core.api.feed.FeedSelection asking = dependency.wanted();
        // A NARROWED STREAM CANNOT BE REWOUND BY WANTING MORE. The cursor
        // moves past what the selection excluded, not around it: a definition
        // skipped at the time it was read is behind the position for good, and
        // a closure that later grows to reach it would wait on a feed that has
        // nothing left to say. It is the quiet case — a face that stopped
        // being complete, with every write still judged and every answer still
        // arriving — so a selection that GAINED a name is read from the head
        // again. Applying is idempotent and dedupes on the version, so the
        // cost is a re-read and never a second write.
        if (lastAskedFor != null && !lastAskedFor.containsAll(asking.canonicals())) {
            sourceFeed.resetConsumer(consumer(), null);
        }
        lastAskedFor = asking.canonicals();
        FeedChunk<FeedItem> chunk = sourceFeed.readFor(consumer(), chunkSize, asking);
        // AN EMPTY CHUNK IS THE END ONLY WHEN IT SAYS SO. A feed that leaves
        // rows out after reading them, as a place's origin leaves out the
        // face, answers a chunk of nothing with a cursor past what it left
        // out. Stopping there without the ack reads the same rows on every
        // round, and nothing behind them ever arrives.
        while (chunk.items().isEmpty() && !chunk.drained() && chunk.nextCursor() != null) {
            String passed = chunk.nextCursor();
            sourceFeed.ack(consumer(), passed);
            chunk = sourceFeed.readFor(consumer(), chunkSize, asking);
            if (chunk.items().isEmpty() && passed.equals(chunk.nextCursor())) {
                break;
            }
        }
        if (chunk.items().isEmpty()) {
            return 0;
        }
        // KEPT, though the upstream was asked to narrow. The selection is an
        // efficiency and this is the promise: a feed that cannot narrow —
        // an older release across a network, a transport that drops the
        // parameter — answers with everything, and nothing undeclared may be
        // applied whatever arrives (REQ-DBO-SYNC-DECLARED-ONLY).
        List<FeedItem> declaredAll = chunk.items().stream()
                .filter(item -> dependency.declaredTypes().contains(item.typeName()))
                .toList();
        // NEVER ITS OWN RECORD BACK. A record this store wrote itself, handed upstream and sent down
        // again, would land as the upstream's copy — read-only to the store that wrote it. Its own
        // stays its own: the copy is passed over, whatever the upstream sent.
        java.util.Set<String> own = toAPlace
                ? ownAmong(declaredAll.stream().map(FeedItem::objectId).toList()) : java.util.Set.of();
        List<FeedItem> declared = declaredAll.stream().filter(item -> !own.contains(item.objectId())).toList();
        if (!applyTogether(declared)) {
            for (FeedItem item : declared) {
                applyItem(item);
            }
        }
        sourceFeed.ack(consumer(), chunk.nextCursor());
        return chunk.items().size();
    }

    /**
     * A chunk of plain upserts as ONE unit: one transaction for the writes,
     * one statement for their origins. Applying a first sync one item at a
     * time cost eight statements and two connections per definition, and a
     * subscriber taking its version from a face root drained two thousand of
     * them before it could serve — measured at twenty seconds, of which the
     * parse this was blamed on was under three.
     *
     * <p>Only a chunk that needs nothing decided per item qualifies: no
     * deletions, no conversion. The first sync onto an empty store is exactly
     * that chunk. An identity conflict is decided per item — a local override
     * shadows, a verbatim copy is skipped — so a unit that meets one is rolled
     * back whole, nothing written, and the chunk takes the per-item path that
     * knows how to decide. Returns false when the chunk did not qualify or
     * was rolled back.
     */
    private boolean applyTogether(List<FeedItem> items) {
        if (items.isEmpty()) {
            return true;
        }
        for (FeedItem item : items) {
            if (item.kind() == ChangeKind.DELETED || item.deleted()
                    || !item.payloadVersion().equals(targetPayloadVersion)) {
                return false;
            }
        }
        List<byte[]> transported = new ArrayList<>(items.size());
        List<PutRequest> requests = new ArrayList<>(items.size());
        for (FeedItem item : items) {
            byte[] payload = sourceGrain != null && sourceGrain.handles(item.typeName())
                    ? sourceGrain.forTransport(item.typeName(), item.payload())
                    : item.payload();
            byte[] stored = targetGrain != null && targetGrain.handles(item.typeName())
                    ? targetGrain.storedFormOf(item.typeName(), payload)
                    : payload;
            transported.add(payload);
            requests.add(new PutRequest(item.typeName(), item.objectId(), null, stored)
                    .stamped(item.shape()));
        }
        try {
            targetStore.transact(requests, cloud.jengu.dbo.core.api.Handling.Authority.SOURCE_TENANT);
        } catch (IdentityConflictException conflict) {
            return false;
        }
        if (targetGrain != null) {
            List<GrainCodec.Part> parts = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                FeedItem item = items.get(i);
                if (targetGrain.handles(item.typeName())) {
                    parts.add(new GrainCodec.Part(item.typeName(), transported.get(i)));
                }
            }
            targetGrain.keep(parts);
        }
        recordOrigins(items, targetPayloadVersion);
        return true;
    }

    /** Re-attempts parked (shadowed) events — the fallback path after a local override is removed. */
    public int reconcile() {
        reading.lock();
        try (cloud.jengu.dbo.core.api.Caller.InRun recorded = underItsRun()) {
            return reconcileHoldingTheStream();
        } finally {
            reading.unlock();
        }
    }

    private int reconcileHoldingTheStream() {
        int applied = 0;
        for (ShadowedEvent shadowed : shadowedEvents()) {
            FeedItem replay = new FeedItem(0, shadowed.objectId(), shadowed.typeName(),
                    shadowed.sourceVersionId(), shadowed.deleted() ? ChangeKind.DELETED : ChangeKind.UPDATED,
                    java.time.Instant.now(), shadowed.payload(), shadowed.deleted(),
                    shadowed.payloadVersion());
            if (tryApply(replay) == null) {
                removeShadow(shadowed.objectId());
                applied++;
            }
        }
        return applied;
    }

    /**
     * Of the objects named, those this store holds as its own: written here, with no stream's origin
     * on them. Ids are minted once, so the same id arriving from upstream is the record this store
     * wrote, come back.
     */
    java.util.Set<String> ownAmong(java.util.Collection<String> objectIds) {
        java.util.Set<String> own = new java.util.HashSet<>();
        List<java.util.UUID> asked = new ArrayList<>();
        for (String id : objectIds) {
            try {
                asked.add(java.util.UUID.fromString(id));
            } catch (IllegalArgumentException notMinted) {
                // not an id a store mints: nothing of its own
            }
        }
        if (asked.isEmpty()) {
            return own;
        }
        String tables = cloud.jengu.dbo.core.api.Domains.tables(targetDomain);
        try (Connection c = targetDs.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT d.id::text FROM %1$s_data d WHERE d.id = ANY(?)
                       AND NOT EXISTS (SELECT 1 FROM %1$s_sync_origin o WHERE o.object_id = d.id)"""
                     .formatted(tables))) {
            ps.setArray(1, c.createArrayOf("uuid", asked.toArray()));
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    own.add(rs.getString(1));
                }
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("which records are this store's own could not be read", e);
        }
        return own;
    }

    private volatile boolean echoesForgotten;

    /** Whether this is a place's records stream from its tenant: where a place's own records can come back. */
    private volatile boolean toAPlace;

    /**
     * This stream as a place's records stream from its tenant: the one where the place's own records, handed home,
     * could come back down. Here a copy of a record the place holds as its own is passed over, and the echoes taken
     * in before are repaired. No other stream does either: a face's rows, taken from an image with the face root's own
     * history, are copies whose first version this stream did not write either.
     */
    public ContentSyncEngine fromItsTenantToAPlace() {
        this.toAPlace = true;
        return this;
    }

    /**
     * Once a stream: what this store wrote itself and was sent back before it was passed over is its
     * own again. A record whose first version a run of this store wrote — not this stream's apply —
     * and which is noted as this stream's copy came back as an echo; the note goes, and the record is
     * writable again by the store that made it.
     *
     * @return how many records were its own again
     */
    public int forgetEchoes() {
        String tables = cloud.jengu.dbo.core.api.Domains.tables(targetDomain);
        String history = cloud.jengu.dbo.core.api.Domains.historyTables(targetDomain) + "_history";
        int forgotten;
        List<cloud.jengu.dbo.core.api.HeldElsewhere> held = new ArrayList<>();
        try (Connection c = targetDs.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("""
                    DELETE FROM %1$s_sync_origin o WHERE o.dependency = ? AND EXISTS (
                      SELECT 1 FROM %2$s h WHERE h.id = o.object_id
                        AND h.version_id = (SELECT min(version_id) FROM %2$s f WHERE f.id = o.object_id)
                        AND h.run IS NOT NULL AND h.run NOT LIKE ?)"""
                    .formatted(tables, history))) {
                ps.setString(1, dependency.name());
                ps.setString(2, PROCESS + "/%");
                forgotten = ps.executeUpdate();
            }
            // What came back is what the upstream holds: the version a stream wrote over the store's own record is
            // the upstream's, so it is held there, and the store does not keep it as its alone for good.
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT d.type, d.id::text, d.version_id FROM %1$s_data d
                      JOIN %2$s h ON h.id = d.id AND h.version_id = d.version_id
                     WHERE h.run = ?
                       AND NOT EXISTS (SELECT 1 FROM %1$s_sync_origin o WHERE o.object_id = d.id)
                       AND NOT EXISTS (SELECT 1 FROM %1$s_held_elsewhere m
                                        WHERE m.object_id = d.id AND m.version_id >= d.version_id)"""
                    .formatted(tables, history))) {
                ps.setString(1, PROCESS + "/" + STEP + "/" + scope());
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        held.add(new cloud.jengu.dbo.core.api.HeldElsewhere(rs.getString(1), rs.getString(2),
                                rs.getLong(3), dependency.name()));
                    }
                }
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("the echoes of this store's own records could not be forgotten", e);
        }
        for (int from = 0; from < held.size(); from += 1_000) {
            targetStore.markHeldElsewhere(held.subList(from, Math.min(held.size(), from + 1_000)));
        }
        return forgotten;
    }

    private void forgetEchoesOnce() {
        if (!toAPlace || echoesForgotten) {
            return;
        }
        echoesForgotten = true;
        forgetEchoes();
    }

    private void applyItem(FeedItem item) {
        String shadowedBy = tryApply(item);
        if (shadowedBy != null) {
            park(item, shadowedBy);
        }
    }

    /**
     * Null when applied; otherwise the id of the LOCAL record whose override
     * shadows this item. Returned rather than swallowed: the shadow row
     * records which record stands in front of it, so the serving path can say
     * so on that record -- a parked shadow was visible only to whoever queried
     * the sync engine, where one can sit unnoticed for a very long time.
     */
    private String tryApply(FeedItem item) {
        if (item.kind() == ChangeKind.DELETED || item.deleted()) {
            // As the replication lane, as a write is: the copy is upstream's,
            // and nobody else may remove it.
            targetStore.delete(item.typeName(), item.objectId(), null,
                    cloud.jengu.dbo.core.api.Handling.Authority.SOURCE_TENANT);
            recordOrigin(item, null);
            return null;
        }
        // REQ-DBO-SYNC-TERMINOLOGY-GRAIN-SURVIVES: what the source STORES is not
        // always what a dependent needs to receive. A CodeSystem is kept as a
        // shell with its concepts in the native form, and a shell alone cannot
        // be rebuilt into anything a dependent can answer with. The stream
        // carries the whole thing; each end keeps its own form.
        byte[] payload = sourceGrain != null && sourceGrain.handles(item.typeName())
                ? sourceGrain.forTransport(item.typeName(), item.payload())
                : item.payload();
        String version = item.payloadVersion();
        try {
            for (int hops = 0; hops < 8 && !version.equals(targetPayloadVersion); hops++) {
                PayloadConverter converter = convertersByFrom.get(version);
                if (converter == null) {
                    throw new IllegalStateException(
                            "no converter from " + version + " toward " + targetPayloadVersion);
                }
                payload = converter.convert(item.typeName(), payload);
                version = converter.toVersion();
            }
            if (!version.equals(targetPayloadVersion)) {
                throw new IllegalStateException("converter chain did not reach " + targetPayloadVersion);
            }
        } catch (RuntimeException conversionFailure) {
            // REQ-DBO-SYNC-CONVERT-ON-APPLY: dead-letter visibly, never skip silently
            deadLetter(item, String.valueOf(conversionFailure.getMessage()));
            return null; // handled (visible); not a shadow
        }
        // Computed before the try, not inside it: the conflict handler
        // compares what WOULD have been written against what is already here,
        // so it has to be in scope where the conflict is caught.
        // the destination takes the wire form apart into its own: concepts
        // to the native store, and the shell back here to be written under
        // the source's identity like everything else
        byte[] stored = targetGrain != null && targetGrain.handles(item.typeName())
                ? targetGrain.storedFormOf(item.typeName(), payload)
                : payload;
        try {
            // As the replication lane, which is what this is. A type declared
            // read-only-here refuses every other caller, and the lane that may
            // write it has to say so — the alternative is inferring it from
            // whichever credential happened to be in play, which would make
            // the shield depend on deployment wiring rather than on what the
            // code is doing.
            // the destination takes the wire form apart into its own: concepts
            // to the native store, and the shell back here to be written under
            // the source's identity like everything else
            // The stamp travels with the copy: a mirrored record keeps the
            // shape stamp of the store that VALIDATED it — the receiving
            // store never did (REQ-DBO-SHAPE-MIRRORED-KEEPS-ITS-STAMP).
            targetStore.put(new PutRequest(item.typeName(), item.objectId(), null, stored)
                            .stamped(item.shape()),
                    cloud.jengu.dbo.core.api.Handling.Authority.SOURCE_TENANT);
            // Only now, with the write ACCEPTED, do the parts with their own
            // home land there: taking a CodeSystem apart before the
            // engine had ruled replaced a local override's concepts with the
            // parked publication's -- the shadow protected the document and
            // lost the answers, and $lookup served the copy shadowing was
            // built to hold back.
            if (targetGrain != null && targetGrain.handles(item.typeName())) {
                targetGrain.keep(item.typeName(), payload);
            }
            recordOrigin(item, version);
            return null;
        } catch (IdentityConflictException conflict) {
            if (alreadyHeldVerbatim(item.typeName(), conflict.existingId(), payload)) {
                // Not an override, and not a stale claim either: the same
                // publication, held here already. Asked FIRST, before
                // anything about where the existing claim came from,
                // because identical content is the same publication whatever
                // route it took — every question below is about a DIFFERENCE,
                // and there is none.
                //
                // Shadowing exists to protect a local DIFFERENCE — somebody
                // here decided something other than what upstream says, and
                // that decision must not be overwritten by a stream. Identical
                // content has no difference to protect, and parking it made a
                // shadow nobody could clear: every round re-attempted it, every
                // round raised a unique-constraint violation in the database
                // log, and removing "the override" was impossible because
                // there was none.
                //
                // The engine's own vocabulary is how this arises. Every tenant
                // is given it at bring-up so that urn:dbo: codes resolve in the
                // tenant that served them; a tenant that also inherits
                // CodeSystem is given the identical publication twice, once by
                // each route.
                //
                // Asked second, it was unreachable for the worst case of all.
                // An upstream that reissues a publication under a new object
                // id — which is what a projection tenant does every time it is
                // cut — delivers two ids for one canonical down ONE
                // dependency. The first applied; the second met its own
                // earlier copy, was read as a stale claim of ours, and threw.
                // The stream stopped at the head of its queue and the tenant
                // never came up at all, over two byte-identical copies of a
                // code system nobody had edited.
                return null;
            }
            if (isStreamedOrigin(conflict.existingId())) {
                // A stale claim from an earlier copy of ours, holding content
                // that DIFFERS from what has now arrived — surface loudly.
                throw conflict;
            }
            return conflict.existingId(); // local override wins: REQ-DBO-SYNC-LOCAL-SHADOWING
        }
    }

    // ---------------------------------------------------------- bookkeeping

    /** REQ-DBO-SYNC-PROVENANCE-COPIES: why this tenant has this object, always answerable. */
    public record Origin(String objectId, String typeName, long sourceVersionId,
            String appliedPayloadVersion, java.time.Instant syncedAt) {}

    public List<Origin> origins() {
        List<Origin> out = new ArrayList<>();
        try (Connection c = targetDs.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT object_id, type, source_version_id, applied_payload_version, synced_at
                     FROM %s_sync_origin WHERE dependency = ? ORDER BY synced_at"""
                     .formatted(Domains.tables(targetDomain)))) {
            ps.setString(1, dependency.name());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Origin(rs.getObject(1).toString(), rs.getString(2), rs.getLong(3),
                            rs.getString(4), rs.getTimestamp(5).toInstant()));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("origin read failed", e);
        }
        return out;
    }

    /**
     * Whether the object already here is byte-identical to what arrived.
     *
     * <p>Byte equality on purpose, rather than "same canonical" — two objects
     * claiming one canonical are the same THING, but only identical content
     * makes them the same VERSION of it, and a stream that treated a differing
     * upstream copy as already-applied would silently drop an update. What is
     * compared is the stored form on both sides: the payload this tenant holds,
     * against the payload about to be written after the grain has taken the
     * wire form apart.
     */
    /**
     * Whether the local claimant already holds this publication, judged on the
     * WHOLE thing. For a grain type the stored form is a shell, and two
     * shells are byte-equal whenever their counts are — so comparing stored
     * forms judged two different code lists to be the same publication, deduped
     * the arrival, and the shadow that should have said 'a local decision
     * stands here' was never parked. The local side is reassembled through the
     * same codec the wire form came through, so identical publications still
     * compare equal byte for byte.
     */
    private boolean alreadyHeldVerbatim(String typeName, String existingId, byte[] arrivingWire) {
        return targetStore.get(typeName, existingId)
                .map(held -> {
                    byte[] local = targetGrain != null && targetGrain.handles(typeName)
                            ? targetGrain.forTransport(typeName, held.payload())
                            : held.payload();
                    return java.util.Arrays.equals(local, arrivingWire);
                })
                .orElse(false);
    }

    /**
     * Of the objects named, those this stream put here: one query for a whole
     * chunk, where asking {@link #isStreamedOrigin} of each would be one per
     * item.
     */
    public java.util.Set<String> streamedAmong(java.util.Collection<String> objectIds) {
        if (objectIds.isEmpty()) {
            return java.util.Set.of();
        }
        try (Connection c = targetDs.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     ("SELECT object_id FROM %s_sync_origin WHERE dependency = ? "
                             + "AND object_id = ANY(?)").formatted(Domains.tables(targetDomain)))) {
            ps.setString(1, dependency.name());
            ps.setArray(2, c.createArrayOf("uuid", objectIds.stream()
                    .map(UUID::fromString).toArray()));
            java.util.Set<String> streamed = new java.util.HashSet<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    streamed.add(rs.getString(1));
                }
            }
            return streamed;
        } catch (SQLException e) {
            throw new IllegalStateException("origin lookup failed", e);
        }
    }

    /**
     * Whether this stream has ever applied anything here.
     *
     * <p>What a dependent that cannot reach its upstream asks before serving:
     * one that already holds what it was given may serve it while the link is
     * down, and one that holds nothing has nothing to serve yet. One row, so
     * the question costs the same for a face as for a single code system.
     */
    public boolean holdsAnything() {
        try (Connection c = targetDs.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     ("SELECT 1 FROM %s_sync_origin WHERE dependency = ? LIMIT 1")
                             .formatted(Domains.tables(targetDomain)))) {
            ps.setString(1, dependency.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("origin lookup failed", e);
        }
    }

    /**
     * Whether THIS stream put that object here.
     *
     * <p>This dependency, not any of them. A tenant can take the same
     * canonical from two upstreams — its face carries the engine's own
     * vocabulary, and so does a zone that publishes structures — and an
     * object another stream wrote is, as far as this one is concerned, held
     * locally: either identical, and nothing to do, or a difference to be
     * parked where somebody can see it.
     *
     * <p>Matching on the object alone made the second stream rethrow forever.
     * A rethrow is for a stale claim left by an earlier copy of OUR OWN, which
     * is a state this stream is responsible for; raising it for another
     * stream's work stopped this one at the head of its queue, and everything
     * behind that item — a zone's actual profiles — never arrived at all,
     * with no dead letter and no parked shadow to say why.
     */
    public boolean isStreamedOrigin(String objectId) {
        try (Connection c = targetDs.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     ("SELECT 1 FROM %s_sync_origin WHERE object_id = ? AND dependency = ?")
                             .formatted(Domains.tables(targetDomain)))) {
            ps.setObject(1, UUID.fromString(objectId));
            ps.setString(2, dependency.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("origin lookup failed", e);
        }
    }

    public record DeadLetter(String objectId, String typeName, long sourceVersionId, String reason) {}

    public List<DeadLetter> deadLetters() {
        List<DeadLetter> out = new ArrayList<>();
        try (Connection c = targetDs.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT object_id, type, source_version_id, reason
                     FROM %s_sync_dlq WHERE dependency = ? ORDER BY created_at"""
                     .formatted(Domains.tables(targetDomain)))) {
            ps.setString(1, dependency.name());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new DeadLetter(rs.getObject(1).toString(), rs.getString(2),
                            rs.getLong(3), rs.getString(4)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("dlq read failed", e);
        }
        return out;
    }

    /** A dependency with dead letters is degraded — visible, never silent. */
    public boolean degraded() {
        return !deadLetters().isEmpty();
    }

    /**
     * An upstream version held back, and what holds it back.
     *
     * @param shadowedBy the local record standing in front of it, or null for
     *        one parked before a shadow said so
     */
    public record ShadowedEvent(String objectId, String typeName, long sourceVersionId,
            byte[] payload, boolean deleted, String payloadVersion, String shadowedBy) {}

    public List<ShadowedEvent> shadowedEvents() {
        List<ShadowedEvent> out = new ArrayList<>();
        try (Connection c = targetDs.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT object_id, type, source_version_id, payload, deleted, payload_version,
                            shadows_object_id
                     FROM %s_sync_shadow WHERE dependency = ?""".formatted(Domains.tables(targetDomain)))) {
            ps.setString(1, dependency.name());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new ShadowedEvent(rs.getObject(1).toString(), rs.getString(2),
                            rs.getLong(3), rs.getBytes(4), rs.getBoolean(5), rs.getString(6),
                            rs.getObject(7) == null ? null : rs.getObject(7).toString()));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("shadow read failed", e);
        }
        return out;
    }

    // ------------------------------------------------------------- plumbing

    private void recordOrigin(FeedItem item, String appliedVersion) {
        recordOrigins(List.of(item), appliedVersion);
    }

    private void recordOrigins(List<FeedItem> items, String appliedVersion) {
        try (Connection c = targetDs.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     INSERT INTO %s_sync_origin
                       (object_id, dependency, type, source_version_id, applied_payload_version, synced_at)
                     VALUES (?, ?, ?, ?, ?, now())
                     ON CONFLICT (object_id) DO UPDATE SET
                       source_version_id = EXCLUDED.source_version_id,
                       applied_payload_version = EXCLUDED.applied_payload_version,
                       synced_at = now()""".formatted(Domains.tables(targetDomain)))) {
            for (FeedItem item : items) {
                ps.setObject(1, UUID.fromString(item.objectId()));
                ps.setString(2, dependency.name());
                ps.setString(3, item.typeName());
                ps.setLong(4, item.versionId());
                ps.setString(5, appliedVersion);
                ps.addBatch();
            }
            ps.executeBatch();
        } catch (SQLException e) {
            throw new IllegalStateException("origin write failed", e);
        }
    }

    private void park(FeedItem item, String shadowedBy) {
        try (Connection c = targetDs.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     INSERT INTO %s_sync_shadow
                       (dependency, object_id, type, source_version_id, payload, deleted, payload_version, parked_at, shadows_object_id)
                     VALUES (?, ?, ?, ?, ?, ?, ?, now(), ?)
                     ON CONFLICT (dependency, object_id) DO UPDATE SET
                       source_version_id = EXCLUDED.source_version_id,
                       payload = EXCLUDED.payload,
                       deleted = EXCLUDED.deleted,
                       payload_version = EXCLUDED.payload_version,
                       parked_at = now(),
                       shadows_object_id = EXCLUDED.shadows_object_id""".formatted(Domains.tables(targetDomain)))) {
            ps.setString(1, dependency.name());
            ps.setObject(2, UUID.fromString(item.objectId()));
            ps.setString(3, item.typeName());
            ps.setLong(4, item.versionId());
            ps.setBytes(5, item.payload());
            ps.setBoolean(6, item.deleted());
            ps.setString(7, item.payloadVersion());
            ps.setObject(8, UUID.fromString(shadowedBy));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("shadow write failed", e);
        }
    }

    private void removeShadow(String objectId) {
        try (Connection c = targetDs.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "DELETE FROM %s_sync_shadow WHERE dependency = ? AND object_id = ?"
                             .formatted(Domains.tables(targetDomain)))) {
            ps.setString(1, dependency.name());
            ps.setObject(2, UUID.fromString(objectId));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("shadow delete failed", e);
        }
    }

    private void deadLetter(FeedItem item, String reason) {
        try (Connection c = targetDs.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     INSERT INTO %s_sync_dlq
                       (dependency, object_id, type, source_version_id, reason, created_at)
                     VALUES (?, ?, ?, ?, ?, now())
                     ON CONFLICT (dependency, object_id, source_version_id) DO NOTHING"""
                     .formatted(Domains.tables(targetDomain)))) {
            ps.setString(1, dependency.name());
            ps.setObject(2, UUID.fromString(item.objectId()));
            ps.setString(3, item.typeName());
            ps.setLong(4, item.versionId());
            ps.setString(5, reason);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("dlq write failed", e);
        }
    }

    private void ensureTables() {
        try (Connection c = targetDs.getConnection()) {
            for (String ddl : List.of(
                    """
                    CREATE TABLE IF NOT EXISTS %s_sync_origin (
                      object_id uuid PRIMARY KEY,
                      dependency text NOT NULL,
                      type text NOT NULL,
                      source_version_id bigint NOT NULL,
                      applied_payload_version text,
                      synced_at timestamptz NOT NULL
                    )""".formatted(Domains.tables(targetDomain)),
                    """
                    CREATE TABLE IF NOT EXISTS %s_sync_shadow (
                      dependency text NOT NULL,
                      object_id uuid NOT NULL,
                      type text NOT NULL,
                      source_version_id bigint NOT NULL,
                      payload bytea NOT NULL,
                      deleted boolean NOT NULL,
                      payload_version text NOT NULL,
                      parked_at timestamptz NOT NULL,
                      shadows_object_id uuid,
                      PRIMARY KEY (dependency, object_id)
                    )""".formatted(Domains.tables(targetDomain)),
                    """
                    CREATE TABLE IF NOT EXISTS %s_sync_dlq (
                      dependency text NOT NULL,
                      object_id uuid NOT NULL,
                      type text NOT NULL,
                      source_version_id bigint NOT NULL,
                      reason text NOT NULL,
                      created_at timestamptz NOT NULL,
                      PRIMARY KEY (dependency, object_id, source_version_id)
                    )""".formatted(Domains.tables(targetDomain)))) {
                try (PreparedStatement ps = c.prepareStatement(ddl)) {
                    ps.execute();
                }
            }
            // A shadow table that predates the column gets it. Asked first: ADD COLUMN IF NOT EXISTS takes the table's
            // exclusive lock even when the column is there, and so waits behind anyone reading it.
            String shadow = Domains.tables(targetDomain) + "_sync_shadow";
            boolean has;
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM pg_attribute WHERE attrelid = to_regclass(?)"
                    + " AND attname = 'shadows_object_id' AND NOT attisdropped")) {
                ps.setString(1, shadow);
                try (var rs = ps.executeQuery()) {
                    has = rs.next();
                }
            }
            if (!has) {
                try (PreparedStatement ps = c.prepareStatement(
                        "ALTER TABLE " + shadow + " ADD COLUMN IF NOT EXISTS shadows_object_id uuid")) {
                    ps.execute();
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("sync schema setup failed", e);
        }
    }
}
