package cloud.jengu.dbo.tenant;

import cloud.jengu.dbo.auth.TenantAuthority;
import cloud.jengu.dbo.core.api.TypeRegistration;
import cloud.jengu.dbo.maintenance.TenantExport;
import cloud.jengu.dbo.maintenance.TenantImport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * A tenant's maintenance surface: take an archive, restore one.
 *
 * <p><b>The owner's key arrives with the request and is never kept.</b> That
 * is the whole shape of this endpoint. §11 decides that the platform operates
 * backups it cannot read and that a restore structurally requires the owner;
 * an endpoint holding a key on the tenant's behalf would quietly convert that
 * property into a promise, and a promise is what it was designed not to be.
 *
 * <p>System-plane only, and explicitly so rather than through the scope
 * matcher: a clinician's {@code user/*.write} must not reach a surface that
 * emits an entire tenant.
 *
 * <p>Streamed rather than buffered. A hospital's history is the volume, and
 * an archive assembled in memory before the first byte reaches the caller is
 * the mistake this codebase has already made twice.
 */
public final class MaintenanceHandler implements HttpHandler {

    /**
     * The key the archive is sealed under, base64, per request: the owner's
     * 32-byte master key, or their X25519 public key (X.509) to take a backup
     * with nothing that opens it — which then opens only with their private key
     * (PKCS#8) on restore.
     */
    public static final String OWNER_KEY_HEADER = "X-Owner-Key";
    /** {@code backup} or {@code portable-export}. */
    public static final String KIND_HEADER = "X-Archive-Kind";

    /**
     * How a backup and a restore copy, through the driver this bundle wires
     * to — the copy its tenant's pool was opened with. The maintenance package
     * is one an embedding host may share, and there it sees another copy of
     * the driver than the pool does.
     */
    static final cloud.jengu.dbo.maintenance.Copying COPYING =
            new cloud.jengu.dbo.maintenance.Copying() {
                @Override
                public long out(java.sql.Connection connection, String sql,
                        java.io.OutputStream to) throws java.sql.SQLException, IOException {
                    return connection.unwrap(org.postgresql.PGConnection.class).getCopyAPI()
                            .copyOut(sql, to);
                }

                @Override
                public long in(java.sql.Connection connection, String sql,
                        java.io.InputStream from) throws java.sql.SQLException, IOException {
                    return connection.unwrap(org.postgresql.PGConnection.class).getCopyAPI()
                            .copyIn(sql, from);
                }
            };
    /** The attestation JSON, base64 — both signatures over the archive's root. */
    public static final String ATTESTATION_HEADER = "X-Archive-Attestation";
    /** The key that sealed the archive, base64 X.509. */
    public static final String VENDOR_KEY_HEADER = "X-Vendor-Key";
    /** The key that countersigned it, base64 X.509. */
    public static final String TENANT_KEY_HEADER = "X-Tenant-Key";

    private final TenantAuthority authority;
    private final DataSource dataSource;
    private final String domain;
    private final List<TypeRegistration> types;
    /** How the face makes a stored form whole for anything leaving the store. */
    private final cloud.jengu.dbo.core.face.GrainCodec grain;
    /** Whether two documents say the same thing — a domain question. */
    private final cloud.jengu.dbo.core.face.DocumentEquivalence equivalence;
    private final cloud.jengu.dbo.core.face.PortableRendering rendering;
    private final String basePath;
    private final cloud.jengu.dbo.maintenance.ImportLedger ledger;

    public MaintenanceHandler(TenantAuthority authority, DataSource dataSource,
            String domain, List<TypeRegistration> types,
            cloud.jengu.dbo.core.face.PortableRendering rendering, String basePath,
            cloud.jengu.dbo.maintenance.ImportLedger ledger) {
        this(authority, dataSource, domain, types, rendering, basePath, ledger,
                null, null, null);
    }

    /**
     * The same, able to run a reshape: the engine to write through and
     * the face to convert with. Both absent — a tenant whose face declares no
     * {@link cloud.jengu.dbo.core.face.ShapeConversion} — leaves the
     * operation refusing by name rather than missing.
     */
    public MaintenanceHandler(TenantAuthority authority, DataSource dataSource,
            String domain, List<TypeRegistration> types,
            cloud.jengu.dbo.core.face.PortableRendering rendering, String basePath,
            cloud.jengu.dbo.maintenance.ImportLedger ledger,
            cloud.jengu.dbo.core.api.ObjectStore engine,
            cloud.jengu.dbo.fhir.common.FhirStoreFacade facade) {
        this(authority, dataSource, domain, types, rendering, basePath, ledger, engine,
                facade, null);
    }

    /**
     * The same, told how the face makes a stored form whole again.
     *
     * <p>An export is a thing leaving this store, and some of what a tenant
     * holds is stored in pieces — a CodeSystem is a shell beside its concepts.
     * The grain codec is what puts such a thing back together for a reader,
     * and is the same one replication already uses.
     */
    public MaintenanceHandler(TenantAuthority authority, DataSource dataSource,
            String domain, List<TypeRegistration> types,
            cloud.jengu.dbo.core.face.PortableRendering rendering, String basePath,
            cloud.jengu.dbo.maintenance.ImportLedger ledger,
            cloud.jengu.dbo.core.api.ObjectStore engine,
            cloud.jengu.dbo.fhir.common.FhirStoreFacade facade,
            cloud.jengu.dbo.core.face.GrainCodec grain) {
        this(authority, dataSource, domain, types, rendering, basePath, ledger, engine,
                facade, grain, null);
    }

    /**
     * The same, told how this domain decides two documents are the same thing.
     *
     * <p>An import asks that on every record: a re-import into the tenant that
     * made the archive has to be a no-op, and the engine's own answer —
     * compare the bytes — calls two documents different because a tool wrote
     * the fields in another order.
     */
    public MaintenanceHandler(TenantAuthority authority, DataSource dataSource,
            String domain, List<TypeRegistration> types,
            cloud.jengu.dbo.core.face.PortableRendering rendering, String basePath,
            cloud.jengu.dbo.maintenance.ImportLedger ledger,
            cloud.jengu.dbo.core.api.ObjectStore engine,
            cloud.jengu.dbo.fhir.common.FhirStoreFacade facade,
            cloud.jengu.dbo.core.face.GrainCodec grain,
            cloud.jengu.dbo.core.face.DocumentEquivalence equivalence) {
        this.equivalence = equivalence;
        this.grain = grain;
        this.engine = engine;
        this.facade = facade;
        this.authority = authority;
        this.dataSource = dataSource;
        this.domain = domain;
        this.types = List.copyOf(types);
        this.rendering = rendering;
        this.basePath = basePath;
        this.ledger = java.util.Objects.requireNonNull(ledger,
                "the tenant's own trail is where a restore is written down");
    }

    private final cloud.jengu.dbo.core.api.ObjectStore engine;
    private final cloud.jengu.dbo.fhir.common.FhirStoreFacade facade;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try {
            String relative = exchange.getRequestURI().getPath().substring(basePath.length());
            while (relative.startsWith("/")) {
                relative = relative.substring(1);
            }
            if (!systemWrite(exchange)) {
                return;
            }
            switch (relative) {
                case "archive" -> archive(exchange);
                case "restore" -> restore(exchange);
                case "import" -> importArchive(exchange);
                case "inventory" -> inventory(exchange);
                case "projection" -> projection(exchange);
                case "reshape" -> reshape(exchange);
                case "reshape/claim" -> reshapeClaim(exchange);
                case "reshape/apply" -> reshapeApply(exchange);
                case "work-feed/drop" -> dropWorkFeedReader(exchange);
                default -> fail(exchange, 404, "not_found", "no such maintenance operation");
            }
        } catch (IllegalArgumentException refused) {
            // the kind guard and the key guard both land here: an operator
            // needs to be told which, so the message travels
            fail(exchange, 400, "invalid_request", String.valueOf(refused.getMessage()));
        } catch (RuntimeException e) {
            // Said here: the operator hears only that it did not complete, so
            // a cause not logged on this side is a cause nobody can find — and
            // a backup or a restore failing is the one an operator must.
            org.slf4j.LoggerFactory.getLogger(MaintenanceHandler.class).error(
                    "maintenance operation failed: path={}", exchange.getRequestURI().getPath(),
                    e);
            fail(exchange, 500, "server_error", "the operation did not complete");
        } finally {
            exchange.close();
        }
    }

    /**
     * Drops a reader of the work feed that is gone for good, so the feed lets
     * go of what it never read.
     *
     * <p>The feed is pruned only past its slowest reader, so one that stopped
     * holds everything after it. The tenant cannot tell stopped from away; the
     * operator who decommissioned it can, and the hourly round names it.
     */
    private void dropWorkFeedReader(HttpExchange exchange) throws IOException {
        Object read = cloud.jengu.dbo.core.wire.RecordWire.read(new String(
                exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        if (!(read instanceof java.util.Map<?, ?> asked)
                || !(asked.get("reader") instanceof String reader)) {
            fail(exchange, 400, "invalid_request", "name the reader: {\"reader\": \"...\"}");
            return;
        }
        boolean dropped = new cloud.jengu.dbo.postgres.PgChangeFeed(dataSource,
                cloud.jengu.dbo.work.WorkModel.DOMAIN).dropConsumer(reader);
        if (!dropped) {
            fail(exchange, 404, "not_found", "no reader of the work feed is called '"
                    + reader + "'; a replication lane is not dropped here");
            return;
        }
        byte[] body = cloud.jengu.dbo.core.wire.RecordWire.write(java.util.Map.of(
                "dropped", reader)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }

    private void archive(HttpExchange exchange) throws IOException {
        byte[] ownerKey = ownerKey(exchange);
        TenantExport.Kind kind = TenantExport.Kind.ofWire(
                Optional.ofNullable(exchange.getRequestHeaders().getFirst(KIND_HEADER))
                        .orElse(TenantExport.Kind.BACKUP.wire()));

        // The response opens before the archive is built, so the bytes flow
        // as they are sealed. A failure after this point cannot become a
        // status code, which is why every guard above runs first.
        exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
        exchange.getResponseHeaders().set(KIND_HEADER, kind.wire());
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            TenantExport.export(dataSource, domain, ownerKey, out, types, kind,
                    rendering, grain, COPYING);
        }
    }

    /**
     * What the tenant holds, before anything is moved.
     *
     * <p>No owner key: this reads no content, only counts. Requiring one
     * would be security theatre — it would suggest the answer discloses
     * something it does not, and would make the report an operator runs
     * before deciding harder to run than the move itself.
     */
    private void inventory(HttpExchange exchange) throws IOException {
        respond(exchange, 200, cloud.jengu.dbo.maintenance.TenantInventory.json(
                cloud.jengu.dbo.maintenance.TenantInventory.of(dataSource),
                cloud.jengu.dbo.maintenance.TenantInventory.deliveryOf(dataSource),
                cloud.jengu.dbo.maintenance.TenantInventory.shapes(dataSource)));
    }

    /**
     * Converts stock stamped below a target major, in place.
     *
     * <p>Query-parameterised rather than bodied: an operator drives this from
     * a shell, and a run is a repeatable question — which type, which shape,
     * which major, how much at a time — not a document.
     */
    private void reshape(HttpExchange exchange) throws IOException {
        java.util.Map<String, String> q = query(exchange);
        String typeName = q.get("type");
        String profile = q.get("profile");
        String target = q.get("target");
        if (typeName == null || profile == null || target == null) {
            fail(exchange, 400, "invalid_request",
                    "reshape needs type, profile and target (the major to converge on)");
            return;
        }
        java.util.Optional<cloud.jengu.dbo.core.face.ShapeConversion> conversion =
                facade == null ? java.util.Optional.empty() : facade.shapeConversion();
        if (engine == null || conversion.isEmpty()) {
            // Named, not silent: "this face cannot convert" and "the operation
            // is broken" look identical from outside, and only one of them is
            // something an operator can act on.
            fail(exchange, 409, "not_convertible", "this tenant's face declares no shape "
                    + "conversion, so a reshape would have nothing to convert with");
            return;
        }
        cloud.jengu.dbo.maintenance.Reshape.Narrowing narrowing =
                narrowingFrom(exchange, q, typeName);
        if (narrowing == null) {
            return;
        }
        cloud.jengu.dbo.maintenance.Reshape.Run run;
        try {
            run = cloud.jengu.dbo.maintenance.Reshape.run(engine, conversion.get(),
                    // the face's own accept path: validated against the pack
                    // and re-stamped by it, exactly like any other write
                    (type, id, expected, payload) -> facade.update(id, expected,
                            new String(payload, java.nio.charset.StandardCharsets.UTF_8)),
                    typeName, profile, Integer.parseInt(target),
                    Integer.parseInt(q.getOrDefault("pageSize", "100")),
                    Integer.parseInt(q.getOrDefault("pages", "10")),
                    q.get("cursor"), narrowing);
        } catch (NumberFormatException notANumber) {
            fail(exchange, 400, "invalid_request",
                    "target, pageSize and pages are numbers: " + notANumber.getMessage());
            return;
        }
        respond(exchange, 200, cloud.jengu.dbo.maintenance.Reshape.json(run));
    }

    /**
     * A page of stock for a converter that is not this store's.
     *
     * <p>Available whether or not the face can convert in process: the
     * hand-back lane is the floor under both cases — the only lane for a
     * face whose model has no converter standard, and the escape hatch for a
     * hop that exceeds one that does.
     */
    private void reshapeClaim(HttpExchange exchange) throws IOException {
        java.util.Map<String, String> q = query(exchange);
        if (engine == null || q.get("type") == null || q.get("profile") == null
                || q.get("target") == null) {
            fail(exchange, 400, "invalid_request",
                    "claim needs type, profile and target (the major to converge on)");
            return;
        }
        cloud.jengu.dbo.maintenance.Reshape.Narrowing narrowing =
                narrowingFrom(exchange, q, q.get("type"));
        if (narrowing == null) {
            return;
        }
        try {
            respond(exchange, 200, cloud.jengu.dbo.maintenance.Reshape.json(
                    cloud.jengu.dbo.maintenance.Reshape.claim(engine, q.get("type"),
                            q.get("profile"), Integer.parseInt(q.get("target")),
                            Integer.parseInt(q.getOrDefault("pageSize", "100")),
                            q.get("cursor"), narrowing)));
        } catch (NumberFormatException notANumber) {
            fail(exchange, 400, "invalid_request",
                    "target and pageSize are numbers: " + notANumber.getMessage());
        }
    }

    /** What steers the walk itself, rather than selecting the stock it walks. */
    private static final java.util.Set<String> STEERING =
            java.util.Set.of("type", "profile", "target", "pageSize", "pages", "cursor");

    /**
     * Parameters that shape a <b>result</b>. A reshape has no result to
     * shape: it walks by pageSize and pages, and the shape it converges on is
     * named by profile and target. Accepting one would mean either ignoring
     * it or letting a second source of the same fact disagree with the first.
     */
    private static final java.util.Set<String> SHAPES_THE_RESULT =
            java.util.Set.of("_count", "_sort", "_summary", "_elements", "_include",
                    "_revinclude", "_offset", "_total", "_shape-below", "_shape-at-least");

    /**
     * The narrowing this request asked for, or {@code null} once it has been
     * refused and answered.
     *
     * <p>Everything that is not this door's own steering is handed to the
     * face's compiler <b>untouched</b>. That is the guarantee worth having:
     * the filter that converts is not a second implementation agreeing with
     * the one that counted, it is the same one, so a gate cannot clear a
     * condition it never measured.
     *
     * <p>Compiled once here, before a single object is converted. An
     * unsupported parameter is refused by name rather than dropped, because a
     * dropped filter on a read shows somebody too much while a dropped filter
     * here <b>writes</b> to everything it was meant to exclude and then
     * reports success.
     */
    private cloud.jengu.dbo.maintenance.Reshape.Narrowing narrowingFrom(HttpExchange exchange,
            java.util.Map<String, String> q, String typeName) throws IOException {
        java.util.Map<String, String> filters = new java.util.LinkedHashMap<>(q);
        filters.keySet().removeAll(STEERING);
        for (String name : filters.keySet()) {
            if (SHAPES_THE_RESULT.contains(name)) {
                fail(exchange, 400, "invalid_request", "'" + name + "' shapes a result and a "
                        + "reshape has none: it walks by pageSize and pages, and converges on "
                        + "the shape named by profile and target");
                return null;
            }
        }
        if (filters.isEmpty()) {
            return cloud.jengu.dbo.maintenance.Reshape.Narrowing.NONE;
        }
        if (facade == null) {
            fail(exchange, 409, "not_aimable", "this tenant serves no face, so a filtered "
                    + "conversion cannot be compiled — and converting everything instead "
                    + "would convert what was excluded");
            return null;
        }
        try {
            facade.narrow(typeName, filters);
        } catch (UnsupportedOperationException cannotAim) {
            // Named, not silent, and for the same reason as 'not convertible'
            // above: "this face cannot be aimed" and "this face converted what
            // you did not ask for" must not look alike from outside.
            fail(exchange, 409, "not_aimable", "this tenant's face compiles no search "
                    + "narrowing, so the filter could not be applied to the conversion");
            return null;
        } catch (RuntimeException refused) {
            fail(exchange, 400, "invalid_request", String.valueOf(refused.getMessage()));
            return null;
        }
        return type -> facade.narrow(type, filters);
    }

    /** Converted forms handed back, re-accepted through the face. */
    private void reshapeApply(HttpExchange exchange) throws IOException {
        java.util.Map<String, String> q = query(exchange);
        String typeName = q.get("type");
        if (engine == null || facade == null || typeName == null) {
            fail(exchange, 400, "invalid_request", "apply needs type");
            return;
        }
        List<cloud.jengu.dbo.maintenance.Reshape.Held> converted;
        try {
            converted = heldFrom(new String(exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
        } catch (RuntimeException unreadable) {
            fail(exchange, 400, "invalid_request",
                    "a handed-back batch is {\"held\":[{id, version, payload}]} with payload "
                            + "base64: " + unreadable.getMessage());
            return;
        }
        respond(exchange, 200, cloud.jengu.dbo.maintenance.Reshape.json(
                cloud.jengu.dbo.maintenance.Reshape.apply(
                        (type, id, expected, payload) -> facade.update(id, expected,
                                new String(payload, java.nio.charset.StandardCharsets.UTF_8)),
                        typeName, q.getOrDefault("profile", ""), converted)));
    }

    /** The handed-back batch, read without a JSON library this module does not have. */
    private static List<cloud.jengu.dbo.maintenance.Reshape.Held> heldFrom(String body) {
        List<cloud.jengu.dbo.maintenance.Reshape.Held> held = new java.util.ArrayList<>();
        java.util.regex.Matcher entry = java.util.regex.Pattern.compile(
                        "\\{\\s*\"id\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"version\"\\s*:\\s*(\\d+)\\s*,"
                                + "\\s*\"payload\"\\s*:\\s*\"([^\"]*)\"\\s*\\}")
                .matcher(body);
        while (entry.find()) {
            held.add(new cloud.jengu.dbo.maintenance.Reshape.Held(entry.group(1),
                    Long.parseLong(entry.group(2)),
                    java.util.Base64.getDecoder().decode(entry.group(3))));
        }
        if (held.isEmpty()) {
            throw new IllegalArgumentException("no entries read");
        }
        return held;
    }

    /** The request's query parameters, decoded. */
    private static java.util.Map<String, String> query(HttpExchange exchange) {
        java.util.Map<String, String> params = new java.util.LinkedHashMap<>();
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    params.put(java.net.URLDecoder.decode(pair.substring(0, eq),
                                    java.nio.charset.StandardCharsets.UTF_8),
                            java.net.URLDecoder.decode(pair.substring(eq + 1),
                                    java.nio.charset.StandardCharsets.UTF_8));
                }
            }
        }
        return params;
    }

    /**
     * Records which configuration commit this tenant is projected from.
     *
     * <p>Written when a projection is applied rather than read when a backup
     * is taken. Those differ whenever the sync is behind, and stamping an
     * archive with the repository's current head would give it a commit its
     * data never saw — worse than no stamp, because it looks like an answer.
     */
    private void projection(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        int at = body.indexOf("\"commit\"");
        if (at < 0) {
            throw new IllegalArgumentException("a commit is required");
        }
        int open = body.indexOf('"', body.indexOf(':', at)) + 1;
        String commit = body.substring(open, body.indexOf('"', open));
        if (!commit.matches("[0-9a-f]{7,64}")) {
            throw new IllegalArgumentException("not a commit sha: " + commit);
        }
        cloud.jengu.dbo.maintenance.ProjectionMarker.record(dataSource,
                cloud.jengu.dbo.maintenance.ProjectionMarker.CONFIG_COMMIT, commit);
        respond(exchange, 200, "{\"status\":\"recorded\"}");
    }

    /**
     * Takes a portable archive into this tenant.
     *
     * <p>Beside {@code restore} rather than inside it, because they are not
     * the same act. A backup restores an INSTALLATION — credentials,
     * configuration, the lot — which is why that route refuses an export by
     * name. This one takes content into a tenant that already exists and
     * already has an authority of its own, and writes it through the tenant's
     * engine, so every record lands audited, policy-guarded and re-stamped
     * like any other write.
     *
     * <p><b>The archive is spooled rather than streamed.</b> An import reads
     * it twice — once to the tag, to check both signatures, and again to
     * apply — because writing first and verifying afterwards is not
     * verification. A request body can be read once, so the bytes land in a
     * file for the second pass; on the heap they would be a tenant's history
     * held whole, which is the thing the export side is written to avoid.
     */
    private void importArchive(HttpExchange exchange) throws IOException {
        if (engine == null || equivalence == null) {
            respond(exchange, 501, "{\"error\":\"this tenant serves no face that can say "
                    + "whether two documents are the same, so an import could not tell a "
                    + "re-import from a rewrite\"}");
            return;
        }
        byte[] ownerKey = ownerKey(exchange);
        java.nio.file.Path spooled = java.nio.file.Files.createTempFile("dbo-import", ".archive");
        try {
            try (java.io.InputStream body = exchange.getRequestBody()) {
                java.nio.file.Files.copy(body, spooled,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            var result = cloud.jengu.dbo.maintenance.TenantImport.importVerified(
                    engine,
                    () -> java.nio.file.Files.newInputStream(spooled),
                    ownerKey,
                    attestation(exchange),
                    publicKey(exchange, VENDOR_KEY_HEADER),
                    publicKey(exchange, TENANT_KEY_HEADER),
                    cloud.jengu.dbo.maintenance.TenantImport.HistoryMode.FRESH,
                    ledger, equivalence, grain,
                    // This tenant's own, built from the data source this
                    // handler already holds: content restores where the
                    // records restore, which is the only place erasure will
                    // later reach it.
                    new cloud.jengu.dbo.postgres.PgBlobStore(dataSource));
            respond(exchange, 200, "{\"imported\":" + result.imported()
                    + ",\"skippedIdentical\":" + result.skippedIdentical() + "}");
        } finally {
            java.nio.file.Files.deleteIfExists(spooled);
        }
    }

    private void restore(HttpExchange exchange) throws IOException {
        byte[] ownerKey = ownerKey(exchange);
        TenantImport.restoreFidelity(dataSource, domain, exchange.getRequestBody(), ownerKey,
                attestation(exchange),
                publicKey(exchange, VENDOR_KEY_HEADER),
                publicKey(exchange, TENANT_KEY_HEADER),
                ledger, COPYING);
        respond(exchange, 200, "{\"status\":\"restored\"}");
    }

    /**
     * The two signatures over the archive's root, as the exporter and the
     * tenant produced them. Required: this store never holds the tenant's key,
     * so an unsigned restore is not something it could complete honestly.
     */
    private cloud.jengu.dbo.maintenance.ArchiveAttestation attestation(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst(ATTESTATION_HEADER);
        if (header == null || header.isBlank()) {
            throw new IllegalArgumentException(ATTESTATION_HEADER + " is required: a restore "
                    + "applies an archive both parties signed, and this store cannot sign for "
                    + "either of them");
        }
        return cloud.jengu.dbo.maintenance.ArchiveAttestation.fromJson(
                new String(Base64.getDecoder().decode(header.trim()), StandardCharsets.UTF_8));
    }

    private byte[] publicKey(HttpExchange exchange, String header) {
        String value = exchange.getRequestHeaders().getFirst(header);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(header + " is required: a signature nobody can "
                    + "check is not evidence");
        }
        return Base64.getDecoder().decode(value.trim());
    }

    private byte[] ownerKey(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst(OWNER_KEY_HEADER);
        if (header == null || header.isBlank()) {
            throw new IllegalArgumentException(OWNER_KEY_HEADER + " is required: the archive is "
                    + "sealed under the tenant owner's key, which this store does not hold");
        }
        byte[] key = Base64.getDecoder().decode(header.trim());
        if (key.length != 32) {
            throw new IllegalArgumentException("the owner key must be 32 bytes (AES-256)");
        }
        return key;
    }

    private boolean systemWrite(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            fail(exchange, 405, "invalid_request", "maintenance operations are POSTed");
            return false;
        }
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        String bearer = header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)
                ? header.substring(7).trim() : null;
        var context = bearer == null ? Optional.<TenantAuthority.AuthContext>empty()
                : authority.validate(bearer);
        // Explicit rather than through the scope matcher: a clinician's
        // user/*.write must never reach a surface that emits a whole tenant.
        boolean systemPlane = context.isPresent()
                && context.get().scopes().contains("system/*.write");
        if (!systemPlane) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
            fail(exchange, context.isEmpty() ? 401 : 403, "access_denied",
                    "maintenance is system-plane only");
            return false;
        }
        return true;
    }

    private void fail(HttpExchange exchange, int status, String error, String detail)
            throws IOException {
        respond(exchange, status, "{\"error\":\"" + error + "\",\"detail\":"
                + quote(detail) + "}");
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String quote(String text) {
        return '"' + text.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }
}
