package cloud.jengu.dbo.postgres;

import cloud.jengu.dbo.core.TypeRegistry;
import cloud.jengu.dbo.core.UuidV7;
import cloud.jengu.dbo.core.api.Criteria;
import cloud.jengu.dbo.core.api.Domains;
import cloud.jengu.dbo.core.api.Envelope;
import cloud.jengu.dbo.core.api.EnvelopeValue;
import cloud.jengu.dbo.core.api.Caller;
import cloud.jengu.dbo.core.api.Handling;
import cloud.jengu.dbo.core.api.HandlingRefusedException;
import cloud.jengu.dbo.core.api.Identifier;
import cloud.jengu.dbo.core.api.IdentityConflictException;
import cloud.jengu.dbo.core.api.IdentityRef;
import cloud.jengu.dbo.core.api.ObjectStore;
import cloud.jengu.dbo.core.api.PayloadConverter;
import cloud.jengu.dbo.core.api.PutRequest;
import cloud.jengu.dbo.core.api.PutResult;
import cloud.jengu.dbo.core.api.StoredObject;
import cloud.jengu.dbo.core.api.VersionChain;
import cloud.jengu.dbo.core.api.TypeRegistration;
import cloud.jengu.dbo.core.api.VersionConflictException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * One tenant's object store over its (dedicated-tier) database. All writes
 * commit data + history + outbox in a single transaction
 * (REQ-DBO-CORE-READ-YOUR-WRITES, REQ-DBO-EVT-TRANSACTIONAL-OUTBOX); every
 * value is a bound parameter (REQ-DBO-CORE-PARAMETERIZED-SQL).
 */
public final class PgObjectStore implements ObjectStore {

    private static final String UNIQUE_VIOLATION = "23505";

    private final DataSource ds;
    private final TypeRegistry registry;
    private final SchemaManager schema;
    private final java.util.Map<String, PayloadConverter> convertersByFrom = new java.util.LinkedHashMap<>();

    public PgObjectStore(DataSource dataSource, List<TypeRegistration> registrations) {
        this(dataSource, registrations, List.of());
    }

    public PgObjectStore(DataSource dataSource, List<TypeRegistration> registrations,
            List<PayloadConverter> converters) {
        this.ds = dataSource;
        this.registry = new TypeRegistry(registrations);
        this.schema = new SchemaManager(dataSource);
        for (PayloadConverter converter : converters) {
            if (convertersByFrom.put(converter.fromVersion(), converter) != null) {
                throw new IllegalArgumentException(
                        "duplicate converter from version " + converter.fromVersion());
            }
        }
        schema.ensureSchema(registry);
    }

    /**
     * Lazy upgrade on read (REQ-DBO-CORE-UPGRADE-ON-READ): walk the converter
     * chain from the stored version to the registration's current version.
     * Stored bytes are never rewritten.
     */
    private StoredObject upgraded(TypeRegistration type, StoredObject stored) {
        if (stored.payloadVersion().equals(type.payloadVersion())) {
            return stored;
        }
        byte[] payload = stored.payload();
        String version = stored.payloadVersion();
        for (int hops = 0; hops < 8 && !version.equals(type.payloadVersion()); hops++) {
            PayloadConverter converter = convertersByFrom.get(version);
            if (converter == null) {
                throw new IllegalStateException("no converter from payload version " + version
                        + " toward " + type.payloadVersion() + " for " + type.typeName());
            }
            payload = converter.convert(type.typeName(), payload);
            version = converter.toVersion();
        }
        if (!version.equals(type.payloadVersion())) {
            throw new IllegalStateException("converter chain did not reach " + type.payloadVersion());
        }
        return new StoredObject(stored.id(), stored.typeName(), stored.versionId(),
                stored.lastUpdated(), payload, stored.deleted(), version, stored.origin(),
                stored.shadowing());
    }

    // ------------------------------------------------------------------ put

    @Override
    public PutResult put(PutRequest request) {
        return put(request, Handling.Authority.TENANT_USERS);
    }

    /**
     * A write that says who is making it. The default caller is
     * {@code TENANT_USERS} — the least-privileged one — so a lane entitled to
     * write data its tenant may not must say so, rather than inheriting the
     * entitlement by being in-process.
     */
    public PutResult put(PutRequest request, Handling.Authority caller) {
        TypeRegistration type = registry.require(request.typeName());
        return inTx(c -> writeObject(c, type, request, caller));
    }

    @Override
    public List<PutResult> transact(List<PutRequest> requests) {
        return transact(requests, Handling.Authority.TENANT_USERS);
    }

    @Override
    public List<PutResult> transact(List<PutRequest> requests, Handling.Authority caller) {
        // Resolve every registration BEFORE the transaction opens: an unknown
        // type refuses the whole unit with nothing begun, rather than half-way.
        List<TypeRegistration> types = requests.stream()
                .map(r -> registry.require(r.typeName())).toList();
        return inTx(c -> {
            if (writableTogether(types, requests)) {
                return writeObjects(c, types, requests, caller);
            }
            List<PutResult> out = new ArrayList<>();
            for (int i = 0; i < requests.size(); i++) {
                out.add(writeObject(c, types.get(i), requests.get(i), caller));
            }
            return out;
        });
    }

    /**
     * Whether a unit can be written as a set of batched statements rather
     * than object by object. Each object's writes are decided in Java once
     * its current row is known, so what the set form needs is that no object
     * depends on another's outcome inside the unit: every id stated and
     * distinct, one domain, and no replayed history — a replay carries its
     * own version and moment, and is rare enough to take the plain path.
     */
    private static boolean writableTogether(List<TypeRegistration> types, List<PutRequest> requests) {
        if (requests.size() < 2) {
            return false;
        }
        java.util.Set<String> ids = new java.util.HashSet<>();
        String domain = types.get(0).domain();
        for (int i = 0; i < requests.size(); i++) {
            PutRequest request = requests.get(i);
            if (request.id() == null || !ids.add(request.id()) || request.carriesRecordedHistory()
                    || !types.get(i).domain().equals(domain)) {
                return false;
            }
        }
        return true;
    }

    /**
     * The unit as batched statements: one lock-and-read for every row, then
     * one statement per table for the whole set. A write is nine round trips
     * on its own, and a tenant taking its version from a face root writes two
     * thousand definitions before it can serve; nine statements for the set
     * instead of nine per row is what makes that a moment rather than a
     * wait. The decisions are the same as {@link #writeObject}'s, made in the
     * same order, on the same locked rows.
     */
    private List<PutResult> writeObjects(Connection c, List<TypeRegistration> types,
            List<PutRequest> requests, Handling.Authority caller) throws SQLException {
        String domain = types.get(0).domain();
        String d = Domains.tables(domain);
        int n = requests.size();
        UUID[] uuids = new UUID[n];
        for (int i = 0; i < n; i++) {
            uuids[i] = UUID.fromString(requests.get(i).id());
        }
        // lock and read every current row at once: version for the check,
        // chain for the link
        java.util.Map<UUID, Object[]> current = new java.util.HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, type, version_id, chain_hash FROM %s_data WHERE id = ANY(?) FOR UPDATE"
                        .formatted(d))) {
            ps.setArray(1, c.createArrayOf("uuid", uuids));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    current.put((UUID) rs.getObject(1),
                            new Object[] {rs.getString(2), rs.getLong(3), rs.getBytes(4)});
                }
            }
        }
        // The rows that were not there are claimed and read again, for the
        // reason claimCreation gives: FOR UPDATE above locked only what exists.
        java.util.List<UUID> absent = new ArrayList<>();
        for (UUID uuid : uuids) {
            if (!current.containsKey(uuid)) {
                absent.add(uuid);
            }
        }
        if (!absent.isEmpty()) {
            claimCreation(c, absent);
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id, type, version_id, chain_hash FROM %s_data WHERE id = ANY(?) FOR UPDATE"
                            .formatted(d))) {
                ps.setArray(1, c.createArrayOf("uuid", absent.toArray()));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        current.put((UUID) rs.getObject(1),
                                new Object[] {rs.getString(2), rs.getLong(3), rs.getBytes(4)});
                    }
                }
            }
        }
        Instant now = Instant.now();
        long[] versions = new long[n];
        boolean[] created = new boolean[n];
        Envelope[] envelopes = new Envelope[n];
        String[] envelopeJson = new String[n];
        String[] shapeJson = new String[n];
        byte[][] chains = new byte[n][];
        for (int i = 0; i < n; i++) {
            PutRequest request = requests.get(i);
            TypeRegistration type = types.get(i);
            Object[] row = current.get(uuids[i]);
            Long version = row != null && type.typeName().equals(row[0]) ? (Long) row[1] : null;
            if (request.expectedVersion() != null) {
                long actual = version == null ? 0 : version;
                if (actual != request.expectedVersion()) {
                    throw new VersionConflictException(type.typeName(), request.id(),
                            request.expectedVersion(), actual);
                }
            }
            created[i] = version == null;
            versions[i] = created[i] ? 1 : version + 1;
            guardWrite(type, request, created[i], caller);
            envelopes[i] = type.extractor().extract(type.typeName(), request.payload());
            shapeIntoEnvelope(envelopes[i], request.shape());
            envelopeJson[i] = JsonbCodec.envelopeJson(envelopes[i].paths());
            shapeJson[i] = shapeJson(request.shape());
            chains[i] = VersionChain.link(row == null ? null : (byte[]) row[2], request.payload(),
                    versions[i], now, false);
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO %s_data (id, type, version_id, last_updated, envelope, payload, deleted, payload_version, chain_hash, shape)
                VALUES (?, ?, ?, ?, ?::jsonb, ?, false, ?, ?, ?::jsonb)
                ON CONFLICT (id) DO UPDATE SET
                  version_id = EXCLUDED.version_id,
                  last_updated = EXCLUDED.last_updated,
                  envelope = EXCLUDED.envelope,
                  payload = EXCLUDED.payload,
                  deleted = false,
                  payload_version = EXCLUDED.payload_version,
                  chain_hash = EXCLUDED.chain_hash,
                  shape = EXCLUDED.shape""".formatted(d))) {
            for (int i = 0; i < n; i++) {
                ps.setObject(1, uuids[i]);
                ps.setString(2, types.get(i).typeName());
                ps.setLong(3, versions[i]);
                ps.setTimestamp(4, Timestamp.from(now));
                ps.setString(5, envelopeJson[i]);
                ps.setBytes(6, requests.get(i).payload());
                ps.setString(7, types.get(i).payloadVersion());
                ps.setBytes(8, chains[i]);
                ps.setString(9, shapeJson[i]);
                ps.addBatch();
            }
            ps.executeBatch();
        }
        replaceIdentifiers(c, domain, types, uuids, envelopes, created);
        replaceReferences(c, domain, uuids, envelopes, created);
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO %s_history (id, version_id, type, last_updated, payload, deleted, payload_version, chain_hash, shape, run)
                VALUES (?, ?, ?, ?, ?, false, ?, ?, ?::jsonb, ?)""".formatted(Domains.historyTables(domain)))) {
            String run = cloud.jengu.dbo.core.api.Caller.run();
            for (int i = 0; i < n; i++) {
                if (!keepsHistory(types.get(i))) {
                    continue; // only its current value, as its handling says
                }
                ps.setObject(1, uuids[i]);
                ps.setLong(2, versions[i]);
                ps.setString(3, types.get(i).typeName());
                ps.setTimestamp(4, Timestamp.from(now));
                ps.setBytes(5, requests.get(i).payload());
                ps.setString(6, types.get(i).payloadVersion());
                ps.setBytes(7, chains[i]);
                ps.setString(8, shapeJson[i]);
                ps.setString(9, run);
                ps.addBatch();
            }
            ps.executeBatch();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO %s_outbox (object_id, type, version_id, kind)
                VALUES (?, ?, ?, ?)""".formatted(d))) {
            for (int i = 0; i < n; i++) {
                ps.setObject(1, uuids[i]);
                ps.setString(2, types.get(i).typeName());
                ps.setLong(3, versions[i]);
                ps.setString(4, created[i] ? "C" : "U");
                ps.addBatch();
            }
            ps.executeBatch();
        }
        List<PutResult> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(new PutResult(requests.get(i).id(), versions[i], created[i]));
        }
        return out;
    }

    /**
     * The set form of {@link #replaceIdentifiers(Connection, TypeRegistration, UUID, List)}:
     * the identity claims of the whole set are asked about in one query per
     * type before any is inserted, and a claim made twice within the set is
     * a conflict between its two makers — the unique index would say so, and
     * the answer is owed before the batch reaches it.
     */
    private void replaceIdentifiers(Connection c, String domain, List<TypeRegistration> types,
            UUID[] uuids, Envelope[] envelopes, boolean[] created) throws SQLException {
        int n = uuids.length;
        UUID[] updated = java.util.stream.IntStream.range(0, n).filter(i -> !created[i])
                .mapToObj(i -> uuids[i]).toArray(UUID[]::new);
        if (updated.length > 0) {
            try (PreparedStatement ps = c.prepareStatement(
                    "DELETE FROM %s_identifier WHERE object_id = ANY(?)".formatted(Domains.tables(domain)))) {
                ps.setArray(1, c.createArrayOf("uuid", updated));
                ps.executeUpdate();
            }
        }
        // claims by type: (system, value) -> the index of the object making it
        java.util.Map<String, java.util.Map<Identifier, Integer>> claims = new java.util.HashMap<>();
        boolean[][] identity = new boolean[n][];
        for (int i = 0; i < n; i++) {
            List<Identifier> identifiers = envelopes[i].identifiers();
            identity[i] = new boolean[identifiers.size()];
            for (int k = 0; k < identifiers.size(); k++) {
                Identifier ident = identifiers.get(k);
                identity[i][k] = registry.isIdentityBearing(types.get(i), ident);
                if (!identity[i][k]) {
                    continue;
                }
                Integer other = claims.computeIfAbsent(types.get(i).typeName(), t -> new java.util.HashMap<>())
                        .putIfAbsent(ident, i);
                if (other != null && other != i) {
                    throw new IdentityConflictException(uuids[other].toString(), uuids[i].toString(), ident);
                }
            }
        }
        for (var byType : claims.entrySet()) {
            TypeRegistration type = types.get(byType.getValue().values().iterator().next());
            String[] systems = byType.getValue().keySet().stream().map(Identifier::system).toArray(String[]::new);
            String[] values = byType.getValue().keySet().stream().map(Identifier::value).toArray(String[]::new);
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT system, value, object_id FROM %s_identifier
                    WHERE type = ? AND identity AND system = ANY(?) AND value = ANY(?)""".formatted(Domains.tables(domain)))) {
                ps.setString(1, byType.getKey());
                ps.setArray(2, c.createArrayOf("text", systems));
                ps.setArray(3, c.createArrayOf("text", values));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Identifier ident = new Identifier(rs.getString(1), rs.getString(2));
                        Integer maker = byType.getValue().get(ident);
                        String holder = rs.getObject(3).toString();
                        if (maker != null && !holder.equals(uuids[maker].toString())) {
                            throw identityConflict(c, type, ident, uuids[maker].toString());
                        }
                    }
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO %s_identifier (type, system, value, object_id, identity)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (type, system, value, object_id) DO NOTHING""".formatted(Domains.tables(domain)))) {
            for (int i = 0; i < n; i++) {
                List<Identifier> identifiers = envelopes[i].identifiers();
                for (int k = 0; k < identifiers.size(); k++) {
                    ps.setString(1, types.get(i).typeName());
                    ps.setString(2, identifiers.get(k).system());
                    ps.setString(3, identifiers.get(k).value());
                    ps.setObject(4, uuids[i]);
                    ps.setBoolean(5, identity[i][k]);
                    ps.addBatch();
                }
            }
            ps.executeBatch();
        }
    }

    private void replaceReferences(Connection c, String domain, UUID[] uuids, Envelope[] envelopes,
            boolean[] created) throws SQLException {
        int n = uuids.length;
        UUID[] updated = java.util.stream.IntStream.range(0, n).filter(i -> !created[i])
                .mapToObj(i -> uuids[i]).toArray(UUID[]::new);
        if (updated.length > 0) {
            try (PreparedStatement ps = c.prepareStatement(
                    "DELETE FROM %s_reference WHERE owner_id = ANY(?)".formatted(Domains.tables(domain)))) {
                ps.setArray(1, c.createArrayOf("uuid", updated));
                ps.executeUpdate();
            }
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO %s_reference (owner_id, ref_type, target_type, target_id)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING""".formatted(Domains.tables(domain)))) {
            boolean any = false;
            for (int i = 0; i < n; i++) {
                for (Envelope.ReferenceEdge edge : envelopes[i].references()) {
                    ps.setObject(1, uuids[i]);
                    ps.setString(2, edge.refType());
                    ps.setString(3, edge.targetType());
                    ps.setString(4, edge.targetId());
                    ps.addBatch();
                    any = true;
                }
            }
            if (any) {
                ps.executeBatch();
            }
        }
    }

    @Override
    public PutResult putIfAbsent(IdentityRef identity, PutRequest request) {
        TypeRegistration type = registry.require(request.typeName());
        Identifier ident = registry.identityIdentifier(type, identity);
        try {
            return inTx(c -> {
                Optional<String> existing = resolveIdentity(c, type, ident);
                if (existing.isPresent()) {
                    long version = currentVersion(c, type, existing.get());
                    return new PutResult(existing.get(), version, false);
                }
                // The request as it was asked, not a four-field copy of it. This
                // rebuilt it from typeName/id/expectedVersion/payload alone, which
                // was every field a PutRequest had when it was written — and
                // silently dropped recordedVersion, recordedAt, restoring and
                // shape as each was added. An identity-keyed create is the FIRST
                // arrival of a replicated record, so what it dropped was exactly
                // the source's version and the source's time, on the one write
                // where they are the whole point.
                return writeObject(c, type, request);
            });
        } catch (IdentityConflictException claimedMeanwhile) {
            // Another writer created this identity between the read above and
            // the write. If-absent is then answered by the record that writer
            // made, exactly as if it had been there first: two callers
            // ensuring one record at once is the ordinary case for replicas,
            // not a conflict. A claim on some OTHER identifier the payload
            // carries is a real conflict, and stays one.
            if (!ident.equals(claimedMeanwhile.identifier())) {
                throw claimedMeanwhile;
            }
            return inTx(c -> {
                String existing = resolveIdentity(c, type, ident).orElseThrow(
                        () -> claimedMeanwhile);
                return new PutResult(existing, currentVersion(c, type, existing), false);
            });
        }
    }

    @Override
    public PutResult putConditional(IdentityRef identity, PutRequest request) {
        return putConditional(identity, request, Handling.Authority.TENANT_USERS);
    }

    @Override
    public PutResult putConditional(IdentityRef identity, PutRequest request,
            Handling.Authority caller) {
        TypeRegistration type = registry.require(request.typeName());
        Identifier ident = registry.identityIdentifier(type, identity);
        return inTx(c -> {
            Optional<String> existing = resolveIdentity(c, type, ident);
            if (existing.isPresent() && !request.isRestore()
                    && caller != Handling.Authority.SOURCE_TENANT
                    && originOf(c, type.domain(), UUID.fromString(existing.get())).isPresent()) {
                // WRITING WHAT A COPY CLAIMS IS SHADOWING IT. The identity
                // names upstream's record, and a write by the tenant is a
                // record of its own in front of it — not an edit of the copy,
                // which would be overwritten or silently disagree.
                existing = Optional.empty();
            }
            String id = existing.orElse(request.id());
            // Same strip, same fix: only the id is decided here, and `with`
            // carries everything else the caller asked for.
            return writeObject(c, type, request.with(id, request.payload()), caller);
        });
    }

    /**
     * Refuses a write the type's declared handling forbids.
     *
     * <p>The refusal names the rule. An opaque denial is indistinguishable from
     * a bug, and the caller has no way to tell whether it asked wrongly or
     * found one.
     *
     * <p><b>A restore passes.</b> Otherwise a backup containing an audit trail
     * or a replicated vocabulary could never be restored, which would make
     * these rules protect the data by losing it. The restore path is not open:
     * it needs the owner master key and an archive both parties signed
     * (§11), so the gate is cryptographic rather than absent.
     *
     * <p><b>So does a copy its source recorded.</b> A version written by the
     * lane at the version and moment another site gave it was admitted by
     * that site's rules when it was written there; refusing it here would
     * hold a declaration the configuration projects, and only that lane
     * writes, away from every place the tenant sends it to.
     */
    private static void guardWrite(TypeRegistration type, PutRequest request,
            boolean created, Handling.Authority caller) {
        if (request.isRestore() || request.carriesRecordedHistory()
                && caller == Handling.Authority.SOURCE_TENANT) {
            return;
        }
        Handling handling = type.handling();
        // The same question the CapabilityStatement asks, so what is advertised
        // and what is accepted cannot drift apart again.
        switch (handling.refusalFor(caller, created)) {
            case APPEND_ONLY -> throw new HandlingRefusedException(type.typeName(),
                    "append-only", "it may be written once and never altered — by anyone, "
                            + "including us");
            case READ_ONLY_HERE -> throw new HandlingRefusedException(type.typeName(),
                    "read-only-here", "it is published by " + handling.authority()
                            + " and only that lane may write it; an edit made here would be "
                            + "silently overwritten by the next sync, or silently kept");
            case null -> { }
        }
        if (handling.requiresARun() && Caller.run() == null) {
            // The change would belong to nothing. History would still have
            // it and audit would still name who, and nobody could say what it
            // was for — which is also the moment the run stops being a complete
            // account of what changed, and stops being usable as a manifest.
            throw new HandlingRefusedException(type.typeName(), "under-a-run",
                    "every change to it belongs to a piece of work, and this write is inside "
                            + "none; open a run for it, or declare the type as writable on its "
                            + "own account");
        }
    }

    private PutResult writeObject(Connection c, TypeRegistration type, PutRequest request) throws SQLException {
        return writeObject(c, type, request, Handling.Authority.TENANT_USERS);
    }

    private PutResult writeObject(Connection c, TypeRegistration type, PutRequest request,
            Handling.Authority caller) throws SQLException {
        String id = request.id() != null ? request.id() : UuidV7.newId();
        UUID uuid = UUID.fromString(id);
        String domain = type.domain();
        String d = Domains.tables(domain);

        Long current = lockVersion(c, domain, type.typeName(), uuid);
        if (current == null) {
            claimCreation(c, List.of(uuid));
            current = lockVersion(c, domain, type.typeName(), uuid);
        }
        if (request.expectedVersion() != null) {
            long actual = current == null ? 0 : current;
            if (actual != request.expectedVersion()) {
                throw new VersionConflictException(type.typeName(), id, request.expectedVersion(), actual);
            }
        }
        long newVersion = current == null ? 1 : current + 1;
        boolean created = current == null;
        guardWrite(type, request, created, caller);
        if (!created) {
            guardCopy(c, type, uuid, request.isRestore(), caller);
        }
        Instant now = Instant.now();
        if (request.carriesRecordedHistory()) {
            // Replaying a history that happened elsewhere: keep its version and
            // its moment. Monotonic or nothing — a version that would land at or
            // below the current one means the replay is out of order or already
            // applied, and either way writing it would corrupt the history this
            // exists to preserve.
            if (current != null && request.recordedVersion() <= current) {
                throw new IllegalArgumentException(type.typeName() + "/" + id
                        + ": restored version " + request.recordedVersion()
                        + " is not above the stored version " + current
                        + " — replay must be in ascending order, and an already-applied"
                        + " version must be skipped rather than rewritten");
            }
            newVersion = request.recordedVersion();
            now = request.recordedAt();
        }

        Envelope envelope = envelopeOf(c, type, request.payload());
        if (!request.isRestore() && caller != Handling.Authority.SOURCE_TENANT) {
            shadowWhatThisClaims(c, type, uuid, envelope.identifiers());
        }
        // The shape dimension derives from the ROW, not from the payload:
        // the extractor stays a pure function of bytes, and the stamp joins
        // the envelope here — the same place reindex re-adds it from the
        // column (REQ-DBO-SHAPE-STAMP-IS-DERIVED).
        shapeIntoEnvelope(envelope, request.shape());
        String envelopeJson = JsonbCodec.envelopeJson(envelope.paths());
        String shapeJson = shapeJson(request.shape());
        // Link this version to the one before it. Computed on the ordinary
        // write path, so a restored version is chained exactly as a live one —
        // a restore that skipped chaining would be the hole the chain closes.
        byte[] chainHash = VersionChain.link(previousChain(c, domain, uuid), request.payload(),
                newVersion, now, false);

        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO %s_data (id, type, version_id, last_updated, envelope, payload, deleted, payload_version, chain_hash, shape)
                VALUES (?, ?, ?, ?, ?::jsonb, ?, false, ?, ?, ?::jsonb)
                ON CONFLICT (id) DO UPDATE SET
                  version_id = EXCLUDED.version_id,
                  last_updated = EXCLUDED.last_updated,
                  envelope = EXCLUDED.envelope,
                  payload = EXCLUDED.payload,
                  deleted = false,
                  payload_version = EXCLUDED.payload_version,
                  chain_hash = EXCLUDED.chain_hash,
                  shape = EXCLUDED.shape""".formatted(d))) {
            ps.setObject(1, uuid);
            ps.setString(2, type.typeName());
            ps.setLong(3, newVersion);
            ps.setTimestamp(4, Timestamp.from(now));
            ps.setString(5, envelopeJson);
            ps.setBytes(6, request.payload());
            ps.setString(7, type.payloadVersion());
            ps.setBytes(8, chainHash);
            ps.setString(9, shapeJson);
            ps.executeUpdate();
        }

        replaceIdentifiers(c, type, uuid, envelope.identifiers());
        replaceReferences(c, domain, uuid, envelope.references(), newVersion == 1);
        insertHistory(c, type.domain(), uuid, type.typeName(), newVersion, now, request.payload(), false,
                type.payloadVersion(), chainHash, shapeJson);
        if (!request.isRestore()) {
            // A restore re-establishes state; it does not change it. The outbox
            // is a log of changes, so restored objects do not belong in it —
            // otherwise a subscription cannot tell a recovered tenant from a
            // busy one, and a hospital's downstream systems receive its entire
            // history as fresh news on the day it is already having its worst
            // day.
            insertOutbox(c, domain, uuid, type.typeName(), newVersion, created ? "C" : "U");
        }

        return new PutResult(id, newVersion, created);
    }

    /**
     * The envelope, the claims and the edges — from the database when the type
     * says its extractor lives there, and from this process otherwise.
     *
     * <p>One statement and one walk. The parts come back as rows rather than
     * as a document to parse, because this module holds the JDBC driver and
     * nothing else, and a JSON reader written here to read what SQL already
     * knows how to shape is a second parser to keep correct.
     */
    private Envelope envelopeOf(Connection c, TypeRegistration type, byte[] payload)
            throws SQLException {
        if (!(type.extractor() instanceof cloud.jengu.dbo.core.api.DatabaseExtractor inTheDatabase)) {
            return type.extractor().extract(type.typeName(), payload);
        }
        Envelope envelope = new Envelope();
        // MATERIALIZED so the function runs once: the whole point of asking
        // for three parts together is that the document is walked once, and an
        // inlined CTE would walk it per branch of the union.
        try (PreparedStatement ps = c.prepareStatement("""
                WITH parts AS MATERIALIZED (SELECT %s(?::jsonb, ?, ?) AS p)
                SELECT 'v'::text, o.key, one::text, NULL::text
                  FROM parts, jsonb_each(p -> 'envelope') AS o(key, arr),
                       jsonb_array_elements(o.arr) AS one
                UNION ALL
                SELECT 'i'::text, x.system, x.value, NULL::text
                  FROM parts, jsonb_to_recordset(p -> 'identifiers')
                       AS x(system text, value text)
                UNION ALL
                SELECT 'r'::text, r."refType", r."targetType", r."targetId"
                  FROM parts, jsonb_to_recordset(p -> 'references')
                       AS r("refType" text, "targetType" text, "targetId" text)"""
                .formatted(inTheDatabase.functionName()))) {
            ps.setString(1, new String(payload, java.nio.charset.StandardCharsets.UTF_8));
            ps.setString(2, type.typeName());
            // Which types are identified by their own url is the registration's
            // knowledge and never the document's; what that identity IS, is the
            // face's. So the engine says which, and the function says what.
            ps.setBoolean(3, type.identityClass()
                    == cloud.jengu.dbo.core.api.IdentityClass.CANONICAL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    switch (rs.getString(1)) {
                        case "v" -> envelope.value(rs.getString(2),
                                JsonbCodec.decodeValue(rs.getString(3)));
                        case "i" -> envelope.identifier(rs.getString(2), rs.getString(3));
                        case "r" -> envelope.reference(rs.getString(2), rs.getString(3),
                                rs.getString(4));
                        default -> throw new IllegalStateException(
                                "the extractor answered with a part this engine does not know: "
                                        + rs.getString(1));
                    }
                }
            }
        }
        return envelope;
    }

    private void replaceIdentifiers(Connection c, TypeRegistration type, UUID id, List<Identifier> identifiers)
            throws SQLException {
        String d = Domains.tables(type.domain());
        try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM %s_identifier WHERE object_id = ?".formatted(d))) {
            ps.setObject(1, id);
            ps.executeUpdate();
        }
        for (Identifier ident : identifiers) {
            boolean identity = registry.isIdentityBearing(type, ident);
            if (identity) {
                // Asked before inserted. An exclusive claim held by
                // another object is an ANTICIPATED answer — the sync lane
                // meets it on every first delivery of a publication the
                // tenant already holds, and resolves it by content. Letting
                // the INSERT discover it made Postgres log an ERROR for every
                // handled case, which buries the log's real errors. The
                // unique index stays as the backstop, so a genuine race still
                // raises — and that one has earned its log line.
                Optional<String> holder = resolveIdentity(c, type, ident);
                if (holder.isPresent() && !holder.get().equals(id.toString())) {
                    throw identityConflict(c, type, ident, id.toString());
                }
            }
            // conflict target scoped to the PK: a duplicate row is a no-op, but a
            // violation of the partial identity-claim index still RAISES —
            // swallowing it would silently merge identities
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO %s_identifier (type, system, value, object_id, identity)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (type, system, value, object_id) DO NOTHING""".formatted(d))) {
                ps.setString(1, type.typeName());
                ps.setString(2, ident.system());
                ps.setString(3, ident.value());
                ps.setObject(4, id);
                ps.setBoolean(5, identity);
                ps.executeUpdate();
            } catch (SQLException e) {
                if (UNIQUE_VIOLATION.equals(e.getSQLState()) && identity) {
                    throw identityConflict(c, type, ident, id.toString());
                }
                throw e;
            }
        }
    }

    private IdentityConflictException identityConflict(Connection c, TypeRegistration type,
            Identifier ident, String claimingId) throws SQLException {
        // the tx is doomed; report the existing claimant read via a fresh connection
        try (Connection c2 = ds.getConnection();
             PreparedStatement ps = c2.prepareStatement("""
                     SELECT object_id FROM %s_identifier
                     WHERE type = ? AND system = ? AND value = ? AND identity""".formatted(Domains.tables(type.domain())))) {
            ps.setString(1, type.typeName());
            ps.setString(2, ident.system());
            ps.setString(3, ident.value());
            try (ResultSet rs = ps.executeQuery()) {
                String existing = rs.next() ? rs.getObject(1).toString() : "unknown";
                return new IdentityConflictException(existing, claimingId, ident);
            }
        }
    }

    /**
     * The edges this object points along, replaced as a set.
     *
     * <p>One statement prepared once and sent as a batch, rather than one
     * prepared and executed per edge. Resources carry about four references
     * each in a real population, so the old shape spent four prepares and four
     * round trips on every write — the single busiest thing in the storage
     * path, measured: 23,781 reference rows against 5,860 data rows.
     *
     * <p>{@code firstVersion} skips the DELETE. A version 1 has no earlier
     * edges to clear, and issuing the statement anyway was a round trip per
     * write to delete nothing.
     */
    private void replaceReferences(Connection c, String domain, UUID id,
            List<Envelope.ReferenceEdge> references, boolean firstVersion) throws SQLException {
        if (!firstVersion) {
            try (PreparedStatement ps = c.prepareStatement(
                    "DELETE FROM %s_reference WHERE owner_id = ?".formatted(Domains.tables(domain)))) {
                ps.setObject(1, id);
                ps.executeUpdate();
            }
        }
        if (references.isEmpty()) {
            return;
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO %s_reference (owner_id, ref_type, target_type, target_id)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING""".formatted(Domains.tables(domain)))) {
            for (Envelope.ReferenceEdge edge : references) {
                ps.setObject(1, id);
                ps.setString(2, edge.refType());
                ps.setString(3, edge.targetType());
                ps.setString(4, edge.targetId());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    @Override
    public int forgetHistoryNotKept(int max) {
        Map<String, List<String>> byDomain = new java.util.LinkedHashMap<>();
        for (TypeRegistration type : registry.all()) {
            if (!keepsHistory(type)) {
                byDomain.computeIfAbsent(type.domain(), d -> new ArrayList<>()).add(type.typeName());
            }
        }
        int[] removed = {0};
        for (Map.Entry<String, List<String>> domain : byDomain.entrySet()) {
            if (removed[0] >= max) {
                break;
            }
            withConnection(c -> {
                // A batch at a time, by the rows' own address: a lane's millions are let go over rounds, never
                // in one statement holding the table.
                try (PreparedStatement ps = c.prepareStatement("""
                        DELETE FROM %1$s_history WHERE ctid IN (
                          SELECT ctid FROM %1$s_history WHERE type = ANY(?::text[]) LIMIT ?)"""
                        .formatted(Domains.historyTables(domain.getKey())))) {
                    ps.setArray(1, c.createArrayOf("text", domain.getValue().toArray()));
                    ps.setInt(2, max - removed[0]);
                    removed[0] += ps.executeUpdate();
                }
                return null;
            });
        }
        return removed[0];
    }

    /**
     * Whether a type keeps its versions: what its handling's durability says. One kept current-only — a lane's
     * position, moving several times a second; a working key rewrapped, which must leave no copy under the old key —
     * keeps its current value alone.
     */
    static boolean keepsHistory(TypeRegistration type) {
        return type.handling() == null
                || type.handling().durability() == cloud.jengu.dbo.core.api.Handling.Durability.VERSIONED;
    }

    private void insertHistory(Connection c, String domain, UUID id, String type, long version,
            Instant at, byte[] payload, boolean deleted, String payloadVersion, byte[] chainHash,
            String shapeJson)
            throws SQLException {
        if (!keepsHistory(registry.require(type))) {
            return; // only its current value, as its handling says
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO %s_history (id, version_id, type, last_updated, payload, deleted, payload_version, chain_hash, shape, run)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)"""
                .formatted(Domains.historyTables(domain)))) {
            ps.setObject(1, id);
            ps.setLong(2, version);
            ps.setString(3, type);
            ps.setTimestamp(4, Timestamp.from(at));
            ps.setBytes(5, payload);
            ps.setBoolean(6, deleted);
            ps.setString(7, payloadVersion);
            ps.setBytes(8, chainHash);
            ps.setString(9, shapeJson);
            // Whose result this is, as the run in force says: the one place
            // every write passes, so no write path can forget to say it.
            ps.setString(10, cloud.jengu.dbo.core.api.Caller.run());
            ps.executeUpdate();
        }
    }

    /**
     * The link the previous version left, or null when this object has none
     * yet. Read under the same lock as the version it belongs to, so two
     * concurrent writers cannot both chain onto the same predecessor.
     */
    /**
     * Walks an object's history and reports the first version whose link does
     * not follow from the one before it.
     *
     * <p>Recomputed rather than compared against a stored expectation: a
     * verifier that trusts a stored answer verifies nothing. Versions written
     * before the chain existed carry no link and are reported as UNCHAINED —
     * an honest distinction, because nothing was ever attested about them and
     * calling that "broken" would cry wolf on every legacy row.
     */
    public ChainCheck verifyChain(String typeName, String id) {
        TypeRegistration type = registry.require(typeName);
        UUID uuid = UUID.fromString(id);
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT version_id, last_updated, payload, deleted, chain_hash
                     FROM %s_history WHERE id = ? ORDER BY version_id"""
                     .formatted(Domains.historyTables(type.domain())))) {
            ps.setObject(1, uuid);
            byte[] previous = VersionChain.GENESIS;
            boolean sawAny = false;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sawAny = true;
                    long version = rs.getLong(1);
                    Instant at = rs.getTimestamp(2).toInstant();
                    byte[] payload = rs.getBytes(3);
                    boolean deleted = rs.getBoolean(4);
                    byte[] stored = rs.getBytes(5);
                    if (stored == null) {
                        return new ChainCheck(ChainCheck.Result.UNCHAINED, version);
                    }
                    byte[] expected = VersionChain.link(previous, payload, version, at, deleted);
                    if (!java.util.Arrays.equals(expected, stored)) {
                        return new ChainCheck(ChainCheck.Result.BROKEN, version);
                    }
                    previous = stored;
                }
            }
            return sawAny
                    ? new ChainCheck(ChainCheck.Result.INTACT, null)
                    : new ChainCheck(ChainCheck.Result.NO_HISTORY, null);
        } catch (SQLException e) {
            throw new IllegalStateException("chain verification failed for " + typeName + "/" + id, e);
        }
    }

    /** What a chain walk found, and where. */
    public record ChainCheck(Result result, Long atVersion) {
        public enum Result { INTACT, BROKEN, UNCHAINED, NO_HISTORY }

        public boolean isIntact() {
            return result == Result.INTACT;
        }
    }

    private byte[] previousChain(Connection c, String domain, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT chain_hash FROM %s_data WHERE id = ?".formatted(Domains.tables(domain)))) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getBytes(1) : null;
            }
        }
    }

    private void insertOutbox(Connection c, String domain, UUID id, String type, long version, String kind)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO %s_outbox (object_id, type, version_id, kind)
                VALUES (?, ?, ?, ?)""".formatted(Domains.tables(domain)))) {
            ps.setObject(1, id);
            ps.setString(2, type);
            ps.setLong(3, version);
            ps.setString(4, kind);
            ps.executeUpdate();
        }
    }

    // ----------------------------------------------------------------- read

    @Override
    public Optional<StoredObject> get(String typeName, String id) {
        TypeRegistration type = registry.require(typeName);
        return withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT d.id, d.type, d.version_id, d.last_updated, d.payload, d.deleted, d.payload_version, d.shape,
                      (SELECT o.dependency FROM %s_sync_origin o WHERE o.object_id = d.id) AS origin,
                  (SELECT s.dependency FROM %s_sync_shadow s WHERE s.shadows_object_id = d.id LIMIT 1) AS shadowing
                    FROM %s_data d WHERE d.id = ? AND d.type = ? AND NOT d.deleted"""
                    .formatted(Domains.tables(type.domain()), Domains.tables(type.domain()), Domains.tables(type.domain())))) {
                ps.setObject(1, UUID.fromString(id));
                ps.setString(2, typeName);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(upgraded(type, read(rs))) : Optional.empty();
                }
            }
        });
    }

    /**
     * What this object points at, read from the edges rather than from the
     * payload.
     *
     * <p>Every write extracts them and every delete takes them away, so this
     * is the same answer a walk of the document would give and it costs one
     * indexed read. An id that is not a uuid is nobody's owner, which is an
     * ordinary answer here: a caller following references out of a page has no
     * reason to know which ids this store minted.
     */
    @Override
    public List<Envelope.ReferenceEdge> edgesOf(String typeName, String id) {
        TypeRegistration type = registry.require(typeName);
        UUID owner;
        try {
            owner = UUID.fromString(id);
        } catch (IllegalArgumentException notOurs) {
            return List.of();
        }
        return withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT ref_type, target_type, target_id FROM %s_reference
                    WHERE owner_id = ? ORDER BY ref_type, target_type, target_id"""
                    .formatted(Domains.tables(type.domain())))) {
                ps.setObject(1, owner);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Envelope.ReferenceEdge> edges = new ArrayList<>();
                    while (rs.next()) {
                        edges.add(new Envelope.ReferenceEdge(
                                rs.getString(1), rs.getString(2), rs.getString(3)));
                    }
                    return edges;
                }
            }
        });
    }

    @Override
    public List<StoredObject> getByIdentifier(String typeName, List<Identifier> identifiers) {
        TypeRegistration type = registry.require(typeName);
        if (identifiers.isEmpty()) {
            return List.of();
        }
        StringBuilder or = new StringBuilder();
        for (int i = 0; i < identifiers.size(); i++) {
            if (i > 0) or.append(" OR ");
            or.append("(i.system = ? AND i.value = ?)");
        }
        // i.type as well as d.type, and it is not redundant: the identifier
        // table's key is (type, system, value, object_id), so a query that
        // constrains only the DATA side leaves the index's leading column
        // free and Postgres falls back to scanning every identifier row.
        //
        // That is O(n) per lookup against a table that grows with every write,
        // and a transaction resolves hundreds of conditional references — so
        // ingest cost went quadratic and a store got measurably slower the
        // fuller it was. Measured on a Pi at 4,019 identifier rows: seq scan
        // 1.17ms and 67 buffers, index-only scan 0.26ms and 6, and the gap
        // widens with every row.
        String sql = """
                SELECT DISTINCT d.id, d.type, d.version_id, d.last_updated, d.payload, d.deleted, d.payload_version, d.shape,
                  (SELECT o.dependency FROM %s_sync_origin o WHERE o.object_id = d.id) AS origin,
                  (SELECT s.dependency FROM %s_sync_shadow s WHERE s.shadows_object_id = d.id LIMIT 1) AS shadowing
                FROM %s_data d
                JOIN %s_identifier i ON i.object_id = d.id
                WHERE d.type = ? AND NOT d.deleted AND i.type = ? AND (%s)"""
                .formatted(Domains.tables(type.domain()), Domains.tables(type.domain()), Domains.tables(type.domain()), Domains.tables(type.domain()), or);
        return withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                int p = 1;
                ps.setString(p++, typeName);
                ps.setString(p++, typeName);
                for (Identifier ident : identifiers) {
                    ps.setString(p++, ident.system());
                    ps.setString(p++, ident.value());
                }
                return readAll(ps).stream().map(o -> upgraded(type, o)).toList();
            }
        });
    }

    @Override
    public List<StoredObject> history(String typeName, String id) {
        TypeRegistration type = registry.require(typeName);
        return withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT h.id, h.type, h.version_id, h.last_updated, h.payload, h.deleted, h.payload_version, h.shape,
                      (SELECT o.dependency FROM %s_sync_origin o WHERE o.object_id = h.id) AS origin,
                      (SELECT s.dependency FROM %s_sync_shadow s WHERE s.shadows_object_id = h.id LIMIT 1) AS shadowing
                    FROM %s_history h WHERE h.id = ? ORDER BY h.version_id"""
                    .formatted(Domains.tables(type.domain()), Domains.tables(type.domain()),
                            Domains.historyTables(type.domain())))) {
                ps.setObject(1, UUID.fromString(id));
                return readAll(ps);
            }
        });
    }

    @Override
    public List<StoredObject> select(Criteria criteria) {
        TypeRegistration type = registry.require(criteria.typeName());
        String domain = type.domain();
        String d = Domains.tables(domain);
        StringBuilder sql = new StringBuilder("""
                SELECT d.id, d.type, d.version_id, d.last_updated, d.payload, d.deleted, d.payload_version, d.shape,
                  (SELECT o.dependency FROM %s_sync_origin o WHERE o.object_id = d.id) AS origin,
                  (SELECT s.dependency FROM %s_sync_shadow s WHERE s.shadows_object_id = d.id LIMIT 1) AS shadowing
                FROM %s_data d WHERE d.type = ? AND NOT d.deleted""".formatted(d, d, d));
        List<Object> params = new ArrayList<>();
        params.add(criteria.typeName());
        appendWhere(criteria, domain, sql, params);
        appendOrder(criteria, sql, true);
        sql.append(" LIMIT ?");
        params.add(criteria.limitValue());

        return withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    ps.setObject(i + 1, params.get(i));
                }
                return readAll(ps).stream().map(o -> upgraded(type, o)).toList();
            }
        });
    }

    @Override
    public long count(Criteria criteria) {
        TypeRegistration type = registry.require(criteria.typeName());
        String domain = type.domain();
        String d = Domains.tables(domain);
        StringBuilder sql = new StringBuilder(
                "SELECT count(*) FROM %s_data d WHERE d.type = ? AND NOT d.deleted".formatted(d));
        List<Object> params = new ArrayList<>();
        params.add(criteria.typeName());
        appendWhere(criteria, domain, sql, params);
        return withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    ps.setObject(i + 1, params.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }

    /** All non-sort predicates, shared by select/page/count. Values are always bound. */
    private void appendWhere(Criteria criteria, String domain, StringBuilder sql, List<Object> params) {
        if (criteria.idEqualsValue() != null) {
            sql.append(" AND d.id = ?");
            params.add(UUID.fromString(criteria.idEqualsValue()));
        }
        if (!criteria.equalsPredicates().isEmpty()) {
            sql.append(" AND d.envelope @> ?::jsonb");
            params.add(JsonbCodec.containmentJson(criteria.equalsPredicates()));
        }
        // One containment per alternative, OR'd. Each branch is still an
        // indexable @>, so the comma costs a branch rather than the index:
        // folding the alternatives into ONE containment document would ask
        // for an object carrying all of them, which is the conjunction this
        // predicate exists to not be.
        for (Criteria.AnyOf any : criteria.anyOfPredicates()) {
            sql.append(" AND (");
            boolean first = true;
            for (cloud.jengu.dbo.core.api.EnvelopeValue value : any.values()) {
                if (!first) {
                    sql.append(" OR ");
                }
                first = false;
                sql.append("d.envelope @> ?::jsonb");
                params.add(JsonbCodec.containmentJson(
                        List.of(new Criteria.Eq(any.path(), value))));
            }
            sql.append(')');
        }
        for (Criteria.StartsWithAny any : criteria.startsWithAnyPredicates()) {
            sql.append(" AND EXISTS (SELECT 1 FROM jsonb_array_elements(d.envelope -> ?) e")
               .append(" WHERE ");
            params.add(any.path());
            boolean first = true;
            for (String prefix : any.prefixes()) {
                if (!first) {
                    sql.append(" OR ");
                }
                first = false;
                sql.append("e->>'v' LIKE ? ESCAPE '\\'");
                params.add(likePrefix(prefix));
            }
            sql.append(')');
        }
        for (Criteria.NotEq ne : criteria.notEqualsPredicates()) {
            sql.append(" AND NOT (d.envelope @> ?::jsonb)");
            params.add(JsonbCodec.containmentJson(
                    List.of(new Criteria.Eq(ne.path(), ne.value()))));
        }
        for (Criteria.OnlyAmong only : criteria.onlyAmongPredicates()) {
            // A record with nothing at the path has no elements to object to,
            // so it passes: COALESCE because the arrow answers null for a
            // path the envelope does not carry.
            sql.append(" AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements(")
               .append("COALESCE(d.envelope -> ?, '[]'::jsonb)) e WHERE ");
            params.add(only.path());
            if (only.values().isEmpty()) {
                sql.append("TRUE)");
            } else {
                sql.append("(e->>'v') NOT IN (")
                   .append(String.join(",", java.util.Collections.nCopies(only.values().size(), "?")))
                   .append("))");
                params.addAll(only.values());
            }
        }
        for (Criteria.StartsWith sw : criteria.startsWithPredicates()) {
            sql.append(" AND EXISTS (SELECT 1 FROM jsonb_array_elements(d.envelope -> ?) e")
               .append(" WHERE e->>'v' LIKE ? ESCAPE '\\')");
            params.add(sw.path());
            params.add(likePrefix(sw.prefix()));
        }
        if (criteria.origin() != null) {
            // Whose a record is lives beside it, in the origin bookkeeping the
            // stream writes, so the question is a join and never a guess from
            // what the payload says about itself.
            String tables = Domains.tables(domain);
            Criteria.Origin origin = criteria.origin();
            sql.append(origin.upstream() ? " AND EXISTS" : " AND NOT EXISTS")
               .append(" (SELECT 1 FROM %s_sync_origin o WHERE o.object_id = d.id".formatted(tables));
            if (origin.dependency() != null) {
                sql.append(" AND o.dependency = ?");
                params.add(origin.dependency());
            }
            sql.append(')');
        }
        for (Criteria.Shape shape : criteria.shapePredicates()) {
            // An inequality over majors: GIN answers equality, so this walks
            // the _shape tokens — one per declared profile, bounded and
            // cheap. The version's leading segment must parse; stamps are
            // written from pack versions the accept door already gated
            // (REQ-DBO-SHAPE-UNPARSEABLE-VERSION-REFUSED), and a legacy
            // stamp that does not parse simply never matches a bound.
            sql.append(" AND EXISTS (SELECT 1 FROM jsonb_array_elements(d.envelope -> '_shape') s")
               .append(" WHERE s->>'s' = ? AND split_part(s->>'v', '.', 1) ~ '^[0-9]+$'")
               .append(" AND (split_part(s->>'v', '.', 1))::int ")
               .append(shape.below() ? "< ?)" : ">= ?)");
            params.add(shape.profile());
            params.add(shape.major());
        }
        for (Criteria.Missing m : criteria.missingPredicates()) {
            sql.append(m.missing() ? " AND NOT jsonb_exists(d.envelope, ?)"
                    : " AND jsonb_exists(d.envelope, ?)");
            params.add(m.path());
        }
        for (Criteria.Range r : criteria.rangePredicates()) {
            sql.append(" AND ").append(Sql.typedPathExpression(r.path(), r.kind()))
               .append(' ').append(rangeOp(r.op())).append(" ?");
            params.add(r.kind() == cloud.jengu.dbo.core.api.ValueKind.NUMBER
                    ? new java.math.BigDecimal(r.value()) : r.value());
        }
        for (Criteria.LastUpdatedRange lu : criteria.lastUpdatedPredicates()) {
            sql.append(" AND d.last_updated ").append(rangeOp(lu.op())).append(" ?");
            params.add(Timestamp.from(lu.value()));
        }
        for (Criteria.Referencing ref : criteria.referencingPredicates()) {
            sql.append(" AND EXISTS (SELECT 1 FROM %s_reference r WHERE r.owner_id = d.id".formatted(Domains.tables(domain)));
            sql.append(" AND r.ref_type = ? AND r.target_type = ? AND r.target_id = ?)");
            params.add(ref.refType());
            params.add(ref.targetType());
            params.add(ref.targetId());
        }
        for (Criteria.ReferencingAny any : criteria.referencingAnyPredicates()) {
            sql.append(" AND EXISTS (SELECT 1 FROM %s_reference r WHERE r.owner_id = d.id".formatted(Domains.tables(domain)));
            sql.append(" AND r.ref_type = ? AND r.target_type = ? AND r.target_id IN (");
            params.add(any.refType());
            params.add(any.targetType());
            for (int i = 0; i < any.targetIds().size(); i++) {
                sql.append(i == 0 ? "?" : ", ?");
                params.add(any.targetIds().get(i));
            }
            sql.append("))");
        }
        for (Criteria.RefMissing rm : criteria.refMissingPredicates()) {
            sql.append(rm.missing() ? " AND NOT EXISTS" : " AND EXISTS")
               .append(" (SELECT 1 FROM %s_reference r WHERE r.owner_id = d.id AND r.ref_type = ?)"
                       .formatted(Domains.tables(domain)));
            params.add(rm.refType());
        }
        for (Criteria.Chained ch : criteria.chainedPredicates()) {
            String td = Domains.tables(registry.require(ch.targetType()).domain());
            switch (ch.target()) {
                case Criteria.ChainTarget.ByIdentifier bi -> {
                    sql.append(" AND EXISTS (SELECT 1 FROM %s_reference r".formatted(Domains.tables(domain)))
                       .append(" JOIN %s_identifier ti ON ti.object_id::text = r.target_id".formatted(td))
                       .append(" AND ti.type = r.target_type WHERE r.owner_id = d.id")
                       .append(" AND r.ref_type = ? AND r.target_type = ?");
                    params.add(ch.refPath());
                    params.add(ch.targetType());
                    if (bi.system() != null) {
                        sql.append(" AND ti.system = ?");
                        params.add(bi.system());
                    }
                    if (bi.value() != null) {
                        sql.append(" AND ti.value = ?");
                        params.add(bi.value());
                    }
                    sql.append(')');
                }
                case Criteria.ChainTarget.ByEq be -> {
                    sql.append(" AND EXISTS (SELECT 1 FROM %s_reference r".formatted(Domains.tables(domain)))
                       .append(" JOIN %s_data td ON td.id::text = r.target_id AND NOT td.deleted".formatted(td))
                       .append(" WHERE r.owner_id = d.id AND r.ref_type = ? AND r.target_type = ?")
                       .append(" AND td.envelope @> ?::jsonb)");
                    params.add(ch.refPath());
                    params.add(ch.targetType());
                    params.add(JsonbCodec.containmentJson(
                            List.of(new Criteria.Eq(be.path(), be.value()))));
                }
            }
        }
    }

    private void appendOrder(Criteria criteria, StringBuilder sql, boolean withDefault) {
        if (criteria.sort() != null) {
            Criteria.Sort s = criteria.sort();
            sql.append(" ORDER BY ").append(Sql.typedPathExpression(s.path(), s.kind()));
            sql.append(s.ascending() ? " ASC" : " DESC").append(" NULLS LAST, d.id");
        } else if (criteria.sortLastUpdatedAscending() != null) {
            String dir = criteria.sortLastUpdatedAscending() ? "" : " DESC";
            sql.append(" ORDER BY d.last_updated").append(dir).append(", d.id").append(dir);
        } else if (withDefault) {
            sql.append(" ORDER BY d.last_updated, d.id");
        }
    }

    private static String likePrefix(String prefix) {
        return prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    private static String rangeOp(Criteria.RangeOp op) {
        return switch (op) {
            case GT -> ">";
            case LT -> "<";
            case GE -> ">=";
            case LE -> "<=";
        };
    }

    @Override
    public cloud.jengu.dbo.core.api.feed.FeedChunk<StoredObject> page(Criteria criteria, String cursor) {
        TypeRegistration type = registry.require(criteria.typeName());
        String domain = type.domain();
        String d = Domains.tables(domain);
        Criteria.Sort s = criteria.sort();
        boolean ascending = s != null ? s.ascending()
                : criteria.sortLastUpdatedAscending() == null || criteria.sortLastUpdatedAscending();
        String sortExpr = s == null ? "d.last_updated" : Sql.typedPathExpression(s.path(), s.kind());

        StringBuilder sql = new StringBuilder("""
                SELECT d.id, d.type, d.version_id, d.last_updated, d.payload, d.deleted, d.payload_version, d.shape,
                  (SELECT o.dependency FROM %s_sync_origin o WHERE o.object_id = d.id) AS origin,
                  (SELECT s.dependency FROM %s_sync_shadow s WHERE s.shadows_object_id = d.id LIMIT 1) AS shadowing, %s AS sort_key
                FROM %s_data d WHERE d.type = ? AND NOT d.deleted""".formatted(d, d, sortExpr, d));
        List<Object> params = new ArrayList<>();
        params.add(criteria.typeName());
        appendWhere(criteria, domain, sql, params);

        if (cursor != null) {
            String[] keyset = Cursors.decodeKeyset(cursor);
            sql.append(" AND (").append(sortExpr).append(", d.id) ")
                    .append(ascending ? ">" : "<").append(" (?, ?)");
            params.add(sortParam(s, keyset[0]));
            params.add(UUID.fromString(keyset[1]));
        }
        String dir = ascending ? "" : " DESC";
        sql.append(" ORDER BY ").append(sortExpr).append(dir).append(", d.id").append(dir)
                .append(" LIMIT ?");
        params.add(criteria.limitValue());

        List<StoredObject> items = new ArrayList<>();
        String[] lastKey = new String[2];
        withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    ps.setObject(i + 1, params.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        items.add(read(rs));
                        // By label, not position: the origin column
                        // sits between the fixed seven and this one, and a
                        // positional read here is how every cursor silently
                        // became the previous row's origin.
                        Object sortKey = rs.getObject("sort_key");
                        lastKey[0] = sortKey instanceof Timestamp ts
                                ? ts.toInstant().toString() : String.valueOf(sortKey);
                        lastKey[1] = rs.getObject(1).toString();
                    }
                }
            }
            return null;
        });
        String next = items.isEmpty() ? null : Cursors.encodeKeyset(lastKey[0], lastKey[1]);
        return new cloud.jengu.dbo.core.api.feed.FeedChunk<>(
                items.stream().map(o -> upgraded(type, o)).toList(), next,
                items.size() < criteria.limitValue());
    }

    private Object sortParam(Criteria.Sort s, String sortValue) {
        if (s == null) {
            return Timestamp.from(Instant.parse(sortValue));
        }
        return switch (s.kind()) {
            case NUMBER -> new java.math.BigDecimal(sortValue);
            case DATE, STRING, TOKEN, REFERENCE -> sortValue; // date keys are fixed-width text
        };
    }

    // --------------------------------------------------------------- delete

    @Override
    public void delete(String typeName, String id, Long expectedVersion) {
        delete(typeName, id, expectedVersion, Handling.Authority.TENANT_USERS);
    }

    /** As {@link #delete(String, String, Long)}, saying who is asking. */
    public void delete(String typeName, String id, Long expectedVersion,
            Handling.Authority caller) {
        TypeRegistration type = registry.require(typeName);
        Handling handling = type.handling();
        // A delete is never a create, so append-only refuses it outright.
        switch (handling.refusalFor(caller, false)) {
            case APPEND_ONLY -> throw new HandlingRefusedException(typeName, "append-only",
                    "it may be written once and never removed — what the system recorded "
                            + "about who did what stays what it recorded");
            case READ_ONLY_HERE -> throw new HandlingRefusedException(typeName,
                    "read-only-here", "it is published by " + handling.authority()
                            + " and only that lane may remove it");
            case null -> { }
        }
        UUID uuid = UUID.fromString(id);
        inTx(c -> {
            guardCopy(c, type, uuid, false, caller);
            tombstone(c, type, uuid, expectedVersion);
            return null;
        });
    }

    /** The deletion itself: a tombstone version, the claims freed, an event. */
    private void tombstone(Connection c, TypeRegistration type, UUID uuid, Long expectedVersion)
            throws SQLException {
        String typeName = type.typeName();
        String id = uuid.toString();
        String domain = type.domain();
        String d = Domains.tables(domain);
        {
            Long current = lockVersion(c, domain, typeName, uuid);
            if (current == null) {
                return; // deleting the absent is a no-op (idempotent)
            }
            if (expectedVersion != null && !expectedVersion.equals(current)) {
                throw new VersionConflictException(typeName, id, expectedVersion, current);
            }
            long newVersion = current + 1;
            Instant now = Instant.now();
            byte[] lastPayload;
            String lastPayloadVersion;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT payload, payload_version FROM %s_data WHERE id = ?".formatted(d))) {
                ps.setObject(1, uuid);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    lastPayload = rs.getBytes(1);
                    lastPayloadVersion = rs.getString(2);
                }
            }
            // A deletion is a version too. An unchained tombstone would be
            // the gap: remove a record, leave no link, and the history reads as
            // if it never held one.
            byte[] tombstoneChain = VersionChain.link(previousChain(c, domain, uuid), lastPayload,
                    newVersion, now, true);
            try (PreparedStatement ps = c.prepareStatement("""
                    UPDATE %s_data SET deleted = true, version_id = ?, last_updated = ?,
                    envelope = '{}'::jsonb, chain_hash = ? WHERE id = ?""".formatted(d))) {
                ps.setLong(1, newVersion);
                ps.setTimestamp(2, Timestamp.from(now));
                ps.setBytes(3, tombstoneChain);
                ps.setObject(4, uuid);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "DELETE FROM %s_identifier WHERE object_id = ?".formatted(d))) {
                ps.setObject(1, uuid);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "DELETE FROM %s_reference WHERE owner_id = ?".formatted(d))) {
                ps.setObject(1, uuid);
                ps.executeUpdate();
            }
            insertHistory(c, type.domain(), uuid, typeName, newVersion, now, lastPayload, true,
                    lastPayloadVersion, tombstoneChain, null);
            insertOutbox(c, domain, uuid, typeName, newVersion, "D");
        }
    }

    /**
     * Refuses changing a record that came from upstream, whatever its type's
     * handling.
     *
     * <p><b>Per record, because the type no longer says.</b> A tenant may take
     * a type from its upstream and author records of it too — a laboratory's
     * catalogue beside the one its zone publishes — so what decides whether a
     * write is the tenant's to make is whose the record is. A copy is its
     * upstream's: an edit made here would be overwritten by the next change
     * upstream, or kept and silently disagree with it. Only the stream that
     * delivered it may change it. Shadowing it is a different act, and is
     * how a tenant puts its own version in front of one.
     */
    private void guardCopy(Connection c, TypeRegistration type, UUID id, boolean restore,
            Handling.Authority caller) throws SQLException {
        if (restore || caller == Handling.Authority.SOURCE_TENANT) {
            return;
        }
        Optional<String> upstream = originOf(c, type.domain(), id);
        if (upstream.isPresent()) {
            throw new HandlingRefusedException(type.typeName(), "read-only-here",
                    "this record came from " + upstream.get() + " and only that stream may "
                            + "change it; write a record of your own with the same identity "
                            + "to shadow it");
        }
    }

    /**
     * A record of the tenant's own claiming what a copy from upstream claims
     * shadows that copy, explicitly.
     *
     * <p>The copy is set aside rather than overwritten: parked exactly as an
     * upstream version that arrives behind a local override is parked, and
     * removed from what is served. So the tenant's record stands in front of
     * it now, the stream keeps it current behind, and deleting the tenant's
     * record brings the upstream's back on the stream's next round — which
     * is what shadowing has always promised, now whichever of the two came
     * first.
     */
    private void shadowWhatThisClaims(Connection c, TypeRegistration type, UUID writer,
            List<Identifier> identifiers) throws SQLException {
        for (Identifier ident : identifiers) {
            if (!registry.isIdentityBearing(type, ident)) {
                continue;
            }
            Optional<String> holder = resolveIdentity(c, type, ident);
            if (holder.isEmpty() || holder.get().equals(writer.toString())) {
                continue;
            }
            UUID copy = UUID.fromString(holder.get());
            Optional<String> upstream = originOf(c, type.domain(), copy);
            if (upstream.isPresent()) {
                setAside(c, type, copy, upstream.get(), writer);
            }
        }
    }

    private void setAside(Connection c, TypeRegistration type, UUID copy, String dependency,
            UUID shadowedBy) throws SQLException {
        String d = Domains.tables(type.domain());
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO %1$s_sync_shadow
                  (dependency, object_id, type, source_version_id, payload, deleted,
                   payload_version, parked_at, shadows_object_id)
                SELECT o.dependency, d.id, d.type, o.source_version_id, d.payload, false,
                       d.payload_version, now(), ?
                  FROM %1$s_data d JOIN %1$s_sync_origin o ON o.object_id = d.id
                 WHERE d.id = ?
                ON CONFLICT (dependency, object_id) DO UPDATE SET
                  source_version_id = EXCLUDED.source_version_id,
                  payload = EXCLUDED.payload,
                  deleted = false,
                  payload_version = EXCLUDED.payload_version,
                  parked_at = now(),
                  shadows_object_id = EXCLUDED.shadows_object_id""".formatted(d))) {
            ps.setObject(1, shadowedBy);
            ps.setObject(2, copy);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM %s_sync_origin WHERE object_id = ?".formatted(d))) {
            ps.setObject(1, copy);
            ps.executeUpdate();
        }
        tombstone(c, type, copy, null);
    }

    /** Which dependency streamed this record here, or empty for the tenant's own. */
    private static Optional<String> originOf(Connection c, String domain, UUID id)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT dependency FROM %s_sync_origin WHERE object_id = ?"
                        .formatted(Domains.tables(domain)))) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        }
    }

    @Override
    public int markHeldElsewhere(List<cloud.jengu.dbo.core.api.HeldElsewhere> marks) {
        // This process's clock, as a version's own moment is: the sweep asks
        // how long ago by the same clock, and a database server's can differ
        // from it by seconds.
        Timestamp now = Timestamp.from(Instant.now());
        return inTx(c -> {
            int held = 0;
            for (cloud.jengu.dbo.core.api.HeldElsewhere mark : marks) {
                TypeRegistration type = registry.require(mark.typeName());
                UUID id;
                try {
                    id = UUID.fromString(mark.id());
                } catch (IllegalArgumentException notAnId) {
                    continue;
                }
                // Only a version this store holds: a mark of anything else
                // would say that a version nobody here has is safe to let go.
                try (PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO %s_held_elsewhere (object_id, type, version_id, marked_at, marked_by)
                        SELECT ?, ?, ?, ?, ? WHERE EXISTS (
                          SELECT 1 FROM %s_history WHERE id = ? AND version_id = ? AND type = ?)
                        ON CONFLICT (object_id, version_id) DO NOTHING
                        RETURNING 1""".formatted(Domains.tables(type.domain()),
                        Domains.historyTables(type.domain())))) {
                    ps.setObject(1, id);
                    ps.setString(2, mark.typeName());
                    ps.setLong(3, mark.version());
                    ps.setTimestamp(4, now);
                    ps.setString(5, mark.by());
                    ps.setObject(6, id);
                    ps.setLong(7, mark.version());
                    ps.setString(8, mark.typeName());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            held++;
                            continue;
                        }
                    }
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT 1 FROM %s_held_elsewhere WHERE object_id = ? AND version_id = ?"
                                .formatted(Domains.tables(type.domain())))) {
                    ps.setObject(1, id);
                    ps.setLong(2, mark.version());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            held++;
                        }
                    }
                }
            }
            return held;
        });
    }

    // -------------------------------------------------------------- rebuild

    @Override
    public List<cloud.jengu.dbo.core.api.Held> inventory(String typeName, List<String> paths) {
        TypeRegistration type = registry.require(typeName);
        String d = Domains.tables(type.domain());
        StringBuilder sql = new StringBuilder("SELECT d.id, d.version_id");
        for (int i = 0; i < paths.size(); i++) {
            // the first value under the path, as the text this codec wrote
            sql.append(", d.envelope -> ? -> 0");
        }
        sql.append(" FROM %s_data d WHERE d.type = ? AND NOT d.deleted ORDER BY d.id".formatted(d));
        Map<UUID, List<Identifier>> identifiers = new java.util.HashMap<>();
        List<cloud.jengu.dbo.core.api.Held> out = new ArrayList<>();
        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT object_id, system, value FROM %s_identifier WHERE type = ?".formatted(d))) {
                ps.setString(1, typeName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        identifiers.computeIfAbsent((UUID) rs.getObject(1), k -> new ArrayList<>())
                                .add(new Identifier(rs.getString(2), rs.getString(3)));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                int p = 1;
                for (String path : paths) {
                    ps.setString(p++, path);
                }
                ps.setString(p, typeName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        UUID id = (UUID) rs.getObject(1);
                        Map<String, cloud.jengu.dbo.core.api.EnvelopeValue> firsts = new java.util.LinkedHashMap<>();
                        for (int i = 0; i < paths.size(); i++) {
                            String value = rs.getString(3 + i);
                            if (value != null) {
                                firsts.put(paths.get(i), JsonbCodec.decodeValue(value));
                            }
                        }
                        out.add(new cloud.jengu.dbo.core.api.Held(id.toString(), rs.getLong(2),
                                List.copyOf(identifiers.getOrDefault(id, List.of())), firsts));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("inventory failed", e);
        }
        return out;
    }

    @Override
    public int rebuildEnvelopes(String typeName) {
        return rebuildEnvelopes(typeName, 500);
    }

    @Override
    public TypeRegistration registrationOf(String typeName) {
        return registry.require(typeName);
    }

    @Override
    public java.util.Collection<TypeRegistration> registrations() {
        return registry.all();
    }

    @Override
    public int reindexUnder(TypeRegistration replacement) {
        // The registration first, then the rebuild that honours it: the
        // rebuild reads the registry (and applies its declared indexes) on the
        // way in, so swapping afterwards would reindex under the old one and
        // leave the store looking rebuilt.
        registry.replace(replacement);
        return rebuildEnvelopes(replacement.typeName());
    }

    /**
     * Chunked reindex: each batch is its own SHORT transaction —
     * a large reindex never pins the instance's xmin for its whole duration
     * (the barrier-liveness lesson applied to our own worst case).
     * Idempotent per object, so interruption just means re-running.
     *
     * @return how many objects this reindex wrote an envelope for. A row
     *         rewritten between being read and being written is left to the
     *         write that rewrote it, whose envelope is already current, and is
     *         not counted — so the number can be lower than the type's row
     *         count while every row ends up current.
     */
    public int rebuildEnvelopes(String typeName, int batchSize) {
        TypeRegistration type = registry.require(typeName);
        schema.applyIndexes(registry);
        String domain = type.domain();
        String d = Domains.tables(domain);
        int total = 0;
        // Where the extractor lives in the database and nothing is behind on
        // its payload version, the whole reindex happens there and no payload
        // crosses the wire. A row that needs upgrading first needs Java the
        // database does not have, and one such row sends the WHOLE type down
        // the ordinary path rather than leaving half of it done here and half
        // there — a reindex that is partly one thing and partly another is the
        // state nobody can reason about afterwards.
        if (type.extractor() instanceof cloud.jengu.dbo.core.api.DatabaseExtractor inTheDatabase
                && nothingIsBehind(type, d)) {
            return rebuiltWhereTheBytesAre(type, d, inTheDatabase, batchSize);
        }
        UUID after = null;
        while (true) {
            final UUID cursor = after;
            record Row(UUID id, byte[] payload, String storedVersion, String shapeJson,
                    long versionId) {}
            record Rebuilt(Row row, Envelope envelope) {}
            // READ. Its own transaction, and nothing but reading happens in
            // it.
            List<Row> batch = inTx(c -> {
                List<Row> rows = new ArrayList<>();
                String sql = cursor == null
                        ? "SELECT id, payload, payload_version, shape, version_id FROM %s_data WHERE type = ? AND NOT deleted ORDER BY id LIMIT ?"
                        : "SELECT id, payload, payload_version, shape, version_id FROM %s_data WHERE type = ? AND NOT deleted AND id > ? ORDER BY id LIMIT ?";
                try (PreparedStatement ps = c.prepareStatement(sql.formatted(d))) {
                    int p = 1;
                    ps.setString(p++, typeName);
                    if (cursor != null) {
                        ps.setObject(p++, cursor);
                    }
                    ps.setInt(p, batchSize);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            rows.add(new Row((UUID) rs.getObject(1), rs.getBytes(2),
                                    rs.getString(3), rs.getString(4), rs.getLong(5)));
                        }
                    }
                }
                return rows;
            });

            // EXTRACT. No transaction is open for this, and that is the whole
            // point of the split: extraction is work in this JVM, and doing it
            // between two statements of an open transaction leaves the
            // connection IDLE IN TRANSACTION for as long as it takes. This
            // store sets `idle_in_transaction_session_timeout = '60s'` on
            // every tenant database, so on a loaded node its own guard
            // terminated its own reindex — and because the shapes consumer is
            // acked before the rebuild runs, the events were not re-read and
            // the index stayed stale behind one warning. A stale envelope does
            // not slow a search down; it makes it MISS, which reads as nothing
            // here.
            List<Rebuilt> rebuilt = new ArrayList<>(batch.size());
            for (Row row : batch) {
                byte[] current = upgraded(type, new StoredObject(row.id().toString(), typeName,
                        0, Instant.EPOCH, row.payload(), false, row.storedVersion())).payload();
                Envelope envelope = type.extractor().extract(typeName, current);
                // rebuilt from the row: the stamp survives a reindex
                // because it never depended on the payload
                shapeIntoEnvelope(envelope, shapeOf(row.shapeJson()));
                rebuilt.add(new Rebuilt(row, envelope));
            }

            // WRITE. Its own transaction, guarded on the version the row had
            // when it was read: a row rewritten in between already carries an
            // envelope extracted from its new payload by the write that
            // changed it, and overwriting that with one derived from the
            // payload we read would put back exactly the staleness this
            // rebuild exists to remove.
            int written = inTx(c -> {
                int kept = 0;
                for (Rebuilt one : rebuilt) {
                    int touched;
                    try (PreparedStatement up = c.prepareStatement(
                            "UPDATE %s_data SET envelope = ?::jsonb WHERE id = ? AND version_id = ?"
                                    .formatted(d))) {
                        up.setString(1, JsonbCodec.envelopeJson(one.envelope().paths()));
                        up.setObject(2, one.row().id());
                        up.setLong(3, one.row().versionId());
                        touched = up.executeUpdate();
                    }
                    if (touched == 0) {
                        continue;
                    }
                    kept++;
                    replaceIdentifiers(c, type, one.row().id(), one.envelope().identifiers());
                    // a reindex rewrites edges for rows that already have them
                    replaceReferences(c, domain, one.row().id(), one.envelope().references(),
                            false);
                }
                return kept;
            });
            // What was written, not what was read: a row left to the write
            // that moved it was not rebuilt by this reindex. The batch size
            // still decides whether there is another batch.
            total += written;
            if (batch.size() < batchSize) {
                return total;
            }
            after = batch.get(batch.size() - 1).id();
        }
    }

    // -------------------------------------------------------------- helpers

    private Optional<String> resolveIdentity(Connection c, TypeRegistration type, Identifier ident)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT object_id FROM %s_identifier
                WHERE type = ? AND system = ? AND value = ? AND identity""".formatted(Domains.tables(type.domain())))) {
            ps.setString(1, type.typeName());
            ps.setString(2, ident.system());
            ps.setString(3, ident.value());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getObject(1).toString()) : Optional.empty();
            }
        }
    }

    private long currentVersion(Connection c, TypeRegistration type, String id) throws SQLException {
        Long v = lockVersion(c, type.domain(), type.typeName(), UUID.fromString(id));
        return v == null ? 0 : v;
    }

    /**
     * Claims the creation of objects that do not exist yet, until this
     * transaction ends.
     *
     * <p>{@code SELECT ... FOR UPDATE} is how a write holds its object while it
     * decides the next version, and it locks rows: an object nobody has written
     * has no row, so two writers creating it at once both read "absent", both
     * decided on version 1, and the second met the first's history row as a
     * duplicate key — a failed write, and for a stream the whole chunk rolled
     * back with it. Two writers of one new object is ordinary: the same
     * definition reaching a tenant by two routes, or a client retrying a
     * create. So the second waits here for the first to commit, reads the row
     * the first made, and writes version 2.
     *
     * <p>Keyed by object and taken in one order, so writers of different
     * objects never wait for each other and two units claiming overlapping sets
     * cannot each hold what the other wants.
     */
    private static void claimCreation(Connection c, java.util.Collection<UUID> ids)
            throws SQLException {
        Long[] keys = ids.stream()
                .map(id -> id.getMostSignificantBits() ^ id.getLeastSignificantBits())
                .distinct().sorted().toArray(Long[]::new);
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT pg_advisory_xact_lock(k)
                FROM (SELECT k FROM unnest(?::bigint[]) AS k ORDER BY k) ordered""")) {
            ps.setArray(1, c.createArrayOf("bigint", keys));
            ps.executeQuery().close();
        }
    }

    private Long lockVersion(Connection c, String domain, String typeName, UUID id)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT version_id FROM %s_data WHERE id = ? AND type = ? FOR UPDATE"
                        .formatted(Domains.tables(domain)))) {
            ps.setObject(1, id);
            ps.setString(2, typeName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    /** The stamp as its column form: a JSONB array of "profile|version". */
    private static String shapeJson(java.util.List<String> shape) {
        if (shape == null || shape.isEmpty()) {
            return null;
        }
        StringBuilder json = new StringBuilder("[");
        for (String entry : shape) {
            if (json.length() > 1) {
                json.append(',');
            }
            json.append('"').append(entry.replace("\\", "\\\\").replace("\"", "\\\""))
                    .append('"');
        }
        return json.append(']').toString();
    }

    /** The column form back to entries. Values are canonical|version — no quotes inside. */
    static java.util.List<String> shapeOf(String shapeJson) {
        if (shapeJson == null || shapeJson.length() < 3) {
            return null;
        }
        java.util.List<String> entries = new ArrayList<>();
        for (String piece : shapeJson.substring(1, shapeJson.length() - 1).split(",")) {
            String trimmed = piece.strip();
            if (trimmed.length() >= 2) {
                entries.add(trimmed.substring(1, trimmed.length() - 1));
            }
        }
        return entries.isEmpty() ? null : entries;
    }

    /** The stamp's search dimension: one token per profile, system|code = profile|version. */
    /**
     * A reindex of a type whose extractor lives in the database, as statements
     * over rows.
     *
     * <p>The ordinary path reads every payload into this process, extracts,
     * and writes back — so reindexing a large type is the whole of it crossing
     * the wire twice for work the database could do where the bytes already
     * are. Here nothing leaves: the batch is chosen, walked and written on the
     * other side, and what comes back is a count and a cursor.
     *
     * <p><b>Only rows already at the current payload version.</b> A reindex
     * also UPGRADES a payload that is behind, and converting one is Java the
     * database does not have. Those rows are left to the ordinary loop, which
     * runs after this and finds only them — usually none.
     *
     * <p><b>Three statements rather than one, deliberately.</b> A DELETE and
     * an INSERT on the same table inside a single statement do not see each
     * other: the insert would meet rows the delete had already removed, and
     * {@code ON CONFLICT DO NOTHING} would drop them silently — a row lost to
     * an optimisation. So the walk lands in a temporary table and the writes
     * follow it in order, inside one transaction.
     */
    /** Whether every row of this type is already at its current payload version. */
    private boolean nothingIsBehind(TypeRegistration type, String d) {
        return inTx(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    ("SELECT count(*) FROM %s_data WHERE type = ? AND NOT deleted"
                            + " AND payload_version <> ?").formatted(d))) {
                ps.setString(1, type.typeName());
                ps.setString(2, type.payloadVersion());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1) == 0;
                }
            }
        });
    }

    private int rebuiltWhereTheBytesAre(TypeRegistration type, String d,
            cloud.jengu.dbo.core.api.DatabaseExtractor inTheDatabase, int batchSize) {
        String[] identityBearing = switch (type.identityClass()) {
            case CANONICAL -> new String[] {Identifier.CANONICAL_SYSTEM};
            case IDENTIFIER -> type.identitySystems().toArray(new String[0]);
            case INTERNAL -> new String[0];
        };
        int total = 0;
        UUID after = null;
        while (true) {
            final UUID cursor = after;
            final int done = total;
            Object[] moved = inTx(c -> {
                try (PreparedStatement walk = c.prepareStatement("""
                        CREATE TEMP TABLE reindexed ON COMMIT DROP AS
                        SELECT b.id,
                               (%s(convert_from(b.payload, 'UTF8')::jsonb, ?, ?)) AS parts,
                               b.shape, b.version_id, false AS kept
                          FROM %s_data b
                         WHERE b.type = ? AND NOT b.deleted
                           AND b.payload_version = ?
                           AND (?::uuid IS NULL OR b.id > ?::uuid)
                         ORDER BY b.id LIMIT ?"""
                        .formatted(inTheDatabase.functionName(), d))) {
                    walk.setString(1, type.typeName());
                    walk.setBoolean(2, type.identityClass()
                            == cloud.jengu.dbo.core.api.IdentityClass.CANONICAL);
                    walk.setString(3, type.typeName());
                    walk.setString(4, type.payloadVersion());
                    walk.setObject(5, cursor);
                    walk.setObject(6, cursor);
                    walk.setInt(7, batchSize);
                    walk.executeUpdate();
                }
                // The shape dimension derives from the ROW and joins the
                // envelope here, exactly as it does on the write path.
                //
                // Written only over the version the walk read, as the
                // ordinary loop is. A write committing between the walk and
                // here already put an envelope from its own payload, and
                // overwriting it with one from the payload the walk read would
                // leave the record found by values it no longer holds. Such a
                // row is left to the write that moved it, and what follows
                // touches only the rows written here — which are locked until
                // this commits, so no write can come between them either.
                try (PreparedStatement up = c.prepareStatement("""
                        WITH written AS (
                        UPDATE %s_data d
                           SET envelope = (r.parts -> 'envelope') || COALESCE(
                                 (SELECT jsonb_build_object('_shape', jsonb_agg(
                                          jsonb_build_object('t', 'tok',
                                              's', substring(e from '^(.*)\\|'),
                                              'v', substring(e from '[^|]*$'))))
                                    FROM jsonb_array_elements_text(
                                             COALESCE(r.shape, '[]'::jsonb)) e
                                   WHERE e LIKE '%%|%%'
                                  HAVING count(*) > 0), '{}'::jsonb)
                          FROM reindexed r
                         WHERE d.id = r.id AND d.version_id = r.version_id
                        RETURNING d.id)
                        UPDATE reindexed r SET kept = true
                          FROM written w
                         WHERE r.id = w.id""".formatted(d))) {
                    up.executeUpdate();
                }
                try (PreparedStatement clear = c.prepareStatement(
                        ("DELETE FROM %s_identifier WHERE object_id IN"
                                + " (SELECT id FROM reindexed WHERE kept)").formatted(d))) {
                    clear.executeUpdate();
                }
                try (PreparedStatement clear = c.prepareStatement(
                        ("DELETE FROM %s_reference WHERE owner_id IN"
                                + " (SELECT id FROM reindexed WHERE kept)").formatted(d))) {
                    clear.executeUpdate();
                }
                try (PreparedStatement ins = c.prepareStatement("""
                        INSERT INTO %s_identifier (type, system, value, object_id, identity)
                        SELECT ?, x.system, x.value, r.id, x.system = ANY (?)
                          FROM reindexed r,
                               jsonb_to_recordset(r.parts -> 'identifiers')
                                   AS x(system text, value text)
                         WHERE r.kept
                        ON CONFLICT DO NOTHING""".formatted(d))) {
                    ins.setString(1, type.typeName());
                    ins.setArray(2, c.createArrayOf("text", identityBearing));
                    ins.executeUpdate();
                }
                try (PreparedStatement ins = c.prepareStatement("""
                        INSERT INTO %s_reference (owner_id, ref_type, target_type, target_id)
                        SELECT r.id, e."refType", e."targetType", e."targetId"
                          FROM reindexed r,
                               jsonb_to_recordset(r.parts -> 'references')
                                   AS e("refType" text, "targetType" text, "targetId" text)
                         WHERE r.kept
                        ON CONFLICT DO NOTHING""".formatted(d))) {
                    ins.executeUpdate();
                }
                try (PreparedStatement counted = c.prepareStatement(
                        "SELECT (SELECT count(*) FROM reindexed),"
                                + " (SELECT id FROM reindexed ORDER BY id DESC LIMIT 1),"
                                + " (SELECT count(*) FROM reindexed WHERE kept)");
                     ResultSet rs = counted.executeQuery()) {
                    rs.next();
                    return new Object[] {rs.getInt(1), rs.getObject(2), rs.getInt(3)};
                }
            });
            // Walked decides where the next batch starts; written is what is
            // reported, because a row left to the write that moved it was not
            // rebuilt here.
            int rows = (Integer) moved[0];
            total = done + (Integer) moved[2];
            if (rows < batchSize) {
                return total;
            }
            after = (UUID) moved[1];
        }
    }

    private static void shapeIntoEnvelope(Envelope envelope, java.util.List<String> shape) {
        if (shape == null) {
            return;
        }
        for (String entry : shape) {
            int bar = entry.lastIndexOf('|');
            if (bar > 0) {
                envelope.value("_shape", EnvelopeValue.token(
                        entry.substring(0, bar), entry.substring(bar + 1)));
            }
        }
    }

    private StoredObject read(ResultSet rs) throws SQLException {
        // By label rather than position for the origin column only: one query
        // appends its own sort_key after the fixed seven, so position eight is
        // not one thing.
        String origin;
        String shadowing;
        String shapeJson;
        try {
            origin = rs.getString("origin");
            shadowing = rs.getString("shadowing");
        } catch (SQLException noSuchColumn) {
            origin = null;
            shadowing = null;
        }
        try {
            shapeJson = rs.getString("shape");
        } catch (SQLException noSuchColumn) {
            shapeJson = null;
        }
        return new StoredObject(
                rs.getObject(1).toString(),
                rs.getString(2),
                rs.getLong(3),
                rs.getTimestamp(4).toInstant(),
                rs.getBytes(5),
                rs.getBoolean(6),
                rs.getString(7),
                origin,
                shadowing,
                shapeOf(shapeJson));
    }

    private List<StoredObject> readAll(PreparedStatement ps) throws SQLException {
        List<StoredObject> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(read(rs));
            }
        }
        return out;
    }

    @FunctionalInterface
    private interface TxBody<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T inTx(TxBody<T> body) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                T result = body.run(c);
                c.commit();
                return result;
            } catch (Throwable t) {
                c.rollback();
                throw t;
            }
        } catch (SQLException e) {
            throw failed("transaction", e);
        }
    }

    private <T> T withConnection(TxBody<T> body) {
        try (Connection c = ds.getConnection()) {
            return body.run(c);
        } catch (SQLException e) {
            throw failed("query", e);
        }
    }

    /**
     * A fatal somebody can act on.
     *
     * <p>"query failed" was the whole of it, and a caller cannot tell a
     * malformed request from a store fault by it — so the only rational
     * response is to retry the same thing for ever, which is what happens:
     * twenty-two of these in one run, against four stores, with nothing to
     * tell them apart or to report.
     *
     * <p>What travels is the SQLSTATE, and deliberately not the database's own
     * sentence. The state is five characters from a closed set and says which
     * kind of wrong this is on its own — an undefined table or column is this
     * store's fault and a deployment's to fix, a bad input syntax is a value
     * that was never going to parse. The sentence beside it names the values
     * the statement was working on, and here those are somebody's identifiers,
     * which is the one thing that may not travel into a message or a log
     * (§14).
     *
     * <p>The cause is kept, so a deployment reading its own stack has
     * everything; what crosses to a caller is the code alone.
     */
    private static IllegalStateException failed(String what, SQLException e) {
        String state = e.getSQLState();
        return new IllegalStateException(state == null || state.isBlank()
                ? what + " failed"
                : what + " failed [SQLSTATE " + state + "]", e);
    }
}
