package cloud.jengu.dbo.fhir.element;

import cloud.jengu.dbo.core.api.Criteria;
import cloud.jengu.dbo.core.api.IdentityRef;
import cloud.jengu.dbo.core.api.ObjectStore;
import cloud.jengu.dbo.fhir.index.BoundCodes;
import cloud.jengu.dbo.fhir.index.DefinitionIndex;
import cloud.jengu.dbo.fhir.index.DefinitionRows;
import cloud.jengu.dbo.fhir.validate.IndexPayloads;
import cloud.jengu.dbo.core.api.PutRequest;
import cloud.jengu.dbo.core.api.PutResult;
import cloud.jengu.dbo.core.api.StoredObject;
import cloud.jengu.dbo.core.api.feed.FeedChunk;
import cloud.jengu.dbo.core.face.PayloadFraming;
import cloud.jengu.dbo.core.face.Payloads;
import cloud.jengu.dbo.fhir.common.FhirOperation;
import cloud.jengu.dbo.fhir.common.FhirStoreFacade;
import cloud.jengu.dbo.fhir.common.FhirTypeConfig;
import cloud.jengu.dbo.fhir.common.ValidationFailedException;
import org.hl7.fhir.r5.model.SearchParameter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The FHIR-facing facade over one tenant's store, driven entirely by what the
 * face declares.
 *
 * <p>There is one of these rather than one per version, and that is the point:
 * validating a write, framing a page, following an {@code _include} and putting
 * the ancestors back are the shape of the operations rather than knowledge
 * about a version. What differs between versions — how a payload parses, what
 * is valid, what a parameter means — is asked of the face, which asks the
 * definitions.
 */
public final class ElementStore implements FhirStoreFacade,
        cloud.jengu.dbo.core.face.ReferenceResolution {

    private final ObjectStore store;
    /** Where the expanded rows live, for a face asked to read them as arrays. */
    private final javax.sql.DataSource rows;
    private final ElementVersion version;
    private final List<FhirTypeConfig> types;
    private final String baseUrl;
    /**
     * Not final: a tenant that writes a StructureDefinition has changed what
     * validation means for it, and the next write is held to the new shape
     * rather than to whatever was true when the tenant came up.
     */
    private volatile Payloads<Object> payloads;
    // A lock rather than a monitor, because building the view reads the
    // database and runs the toolchain, and a virtual thread holding a
    // monitor through that pins its carrier.
    private final java.util.concurrent.locks.ReentrantLock building =
            new java.util.concurrent.locks.ReentrantLock();
    private final PayloadFraming framing;
    /** Null when this store validates against carried definitions alone. */
    private final Terms terms;

    /**
     * Where this tenant's definitions are held expanded, or null for a store
     * with no database of its own — the engine's own extraction path and
     * every caller that builds a facade to read one document.
     */
    private final cloud.jengu.dbo.definitions.DefinitionStore definitions;

    /** What the database said about a write beside what the toolchain said. */
    private final AdvisoryVerdicts advisory = new AdvisoryVerdicts();
    /**
     * The canonical urls the validation view was built from.
     *
     * <p>Held because the store can carry a profile the view does not: a shape
     * arrives by replication, by restore, or by a lane, and the view is built
     * from what was there when it was built. Knowing which is which is what
     * lets a claim on a held-but-unloaded shape be answered by loading it,
     * rather than by telling its author the tenant does not have a profile it
     * is holding.
     */
    private volatile java.util.Set<String> shapesInView = java.util.Set.of();
    /**
     * What this TENANT has authored, by type — empty for almost every tenant.
     *
     * <p>Not final, for the same reason {@link #payloads} is not: a tenant that
     * writes a SearchParameter has changed what its own data can be asked, and
     * the next search is answered under the new set rather than the one that
     * was true at bring-up.
     *
     * <p>Published only once the reindex behind it has finished. A parameter
     * that answered before its rows were extracted would return the handful
     * written since it arrived and silently omit the rest, which is a worse
     * answer than the refusal it replaced.
     */
    private volatile Map<String, List<SearchParameter>> authoredHere = Map.of();

    @SuppressWarnings("unchecked")
    /**
     * What is declared here, so a step id can be asked about.
     *
     * <p>Given rather than discovered. A face inside a bundle scanning the
     * classpath finds whatever is on it and cannot load half of it, which is
     * exactly how this arrived: a ServiceLoader in a field initialiser turned a
     * container's tenant bring-up into "not a subtype".
     */
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(ElementStore.class);

    private final cloud.jengu.dbo.core.process.Steps steps;

    ElementStore(ObjectStore store, ElementVersion version, List<FhirTypeConfig> types,
            String baseUrl) {
        this(store, version, types, baseUrl, cloud.jengu.dbo.core.process.Steps.of());
    }

    ElementStore(ObjectStore store, ElementVersion version, List<FhirTypeConfig> types,
            String baseUrl, cloud.jengu.dbo.core.process.Steps steps) {
        this(store, version, types, baseUrl, steps, null);
    }

    /**
     * The tenant-terminology form: validation consults {@code terms} for
     * systems the carried definitions do not answer. Null keeps the
     * shared, definitions-only payloads — the engine's own extraction path
     * and every caller with no tenant database stay exactly as they were.
     */
    ElementStore(ObjectStore store, ElementVersion version, List<FhirTypeConfig> types,
            String baseUrl, cloud.jengu.dbo.core.process.Steps steps, Terms terms) {
        this(store, version, types, baseUrl, steps, terms, null);
    }

    /**
     * The expanded-definitions form: a structure the tenant holds is taken
     * apart into rows when it arrives, so what checks it never reads the
     * definition again.
     */
    @SuppressWarnings("unchecked")
    ElementStore(ObjectStore store, ElementVersion version, List<FhirTypeConfig> types,
            String baseUrl, cloud.jengu.dbo.core.process.Steps steps, Terms terms,
            cloud.jengu.dbo.definitions.DefinitionStore definitions) {
        this(store, version, types, baseUrl, steps, terms, definitions, null);
    }

    /**
     * The same, holding the source the expanded rows live in.
     *
     * <p>Only so that this face can be ASKED to read them as arrays: the
     * definitions above are built from the same source, and what is new is
     * reading the rows rather than parsing them into a model. Null wherever a
     * caller has no tenant database, which is every caller that had none.
     */
    ElementStore(ObjectStore store, ElementVersion version, List<FhirTypeConfig> types,
            String baseUrl, cloud.jengu.dbo.core.process.Steps steps, Terms terms,
            cloud.jengu.dbo.definitions.DefinitionStore definitions,
            javax.sql.DataSource rows) {
        this(store, version, types, baseUrl, steps, terms, definitions, rows, false);
    }

    /**
     * The same, told whether this tenant DECLARED that its writes are judged
     * from the index.
     */
    ElementStore(ObjectStore store, ElementVersion version, List<FhirTypeConfig> types,
            String baseUrl, cloud.jengu.dbo.core.process.Steps steps, Terms terms,
            cloud.jengu.dbo.definitions.DefinitionStore definitions,
            javax.sql.DataSource rows, boolean indexFace) {
        this.indexFace = indexFace;
        this.rows = rows;
        this.definitions = definitions;
        this.steps = steps;
        this.store = store;
        this.version = version;
        this.types = List.copyOf(types);
        this.baseUrl = baseUrl;
        this.terms = terms;
        this.framing = new ElementFraming();
    }

    /** What the tenant declared: judged from the index, or from a context. */
    private final boolean indexFace;

    /**
     * Whether this face reads the index instead of a context.
     *
     * <p>Declared by the tenant, and the system property beside it is what
     * the declaration replaced — kept only so a measurement can turn one face
     * into the other on a tenant that declared neither.
     *
     * <p><b>Rows or nothing.</b> There is no index without them, and a face
     * that read an empty one would not refuse anything: an element nobody
     * holds a definition for is an element nobody objects to, so every write
     * would be accepted and every one of them would look checked. A tenant
     * whose rows have not arrived is served by the context until they do.
     */
    private boolean asked() {
        return rows != null && (indexFace || Boolean.getBoolean("dbo.payloads.index"));
    }

    /**
     * BOTH SEAMS, OR NEITHER. A write reads its payload and builds its
     * envelope, and they are two different objects: swapping only the first
     * left every write reaching for a worker context anyway, through the
     * extractor, and a real write said so where no comparison had.
     */
    private IndexPayloads fromTheIndex() {
        if (!asked()) {
            return null;
        }
        IndexPayloads answering = fromTheIndex;
        if (answering == null) {
            Set<String> seeds = new java.util.LinkedHashSet<>();
            for (FhirTypeConfig type : types) {
                seeds.add("http://hl7.org/fhir/StructureDefinition/" + type.typeName());
            }
            // And the tenant's own, which is where a pinned value or a slice
            // lives — the half a version's own definitions never exercise.
            seeds.addAll(profilesForTheView());
            DefinitionIndex index = DefinitionRows.over(rows,
                    DefinitionRows.closureOf(rows, seeds));
            // AN EMPTY INDEX IS NOT AN ANSWER. Nothing is wrong with a
            // document nobody holds a definition for, so a face reading no
            // rows accepts every write and reports each one as checked. A
            // tenant whose face has not arrived yet is in exactly that state,
            // and it is the state a bring-up passes through rather than an
            // error, so the context serves until the rows are there and this
            // is asked again.
            if (index.structures() == 0) {
                LOG.warn("this face was declared to judge writes from the index and the index "
                        + "holds no structure yet, so the loaded specification answers: "
                        + "version={}", version.code());
                return null;
            }
            fromTheIndex = answering = new IndexPayloads(index, BoundCodes.over(rows, index));
            LOG.info("the index answers this face: version={} structures={} elements={}",
                    version.code(), index.structures(), index.elements());
        }
        return answering;
    }

    private IndexPayloads fromTheIndex;
    private List<DefinitionRows.Parameter> compiled;

    /** The parameters the cut compiled, for the extractor that runs them. */
    List<DefinitionRows.Parameter> compiledParameters() {
        if (!asked()) {
            return List.of();
        }
        List<DefinitionRows.Parameter> held = compiled;
        if (held == null) {
            List<String> declared = new java.util.ArrayList<>();
            for (FhirTypeConfig type : types) {
                declared.add(type.typeName());
            }
            compiled = held = DefinitionRows.parametersFor(rows, declared);
        }
        return held;
    }

    /**
     * The validation view, built the first time something needs it rather
     * than when the store is. A store is built at mount, before a tenant on
     * a face has drained its definitions and before a root has loaded its
     * own; a view built then would be built from the carried packages, and
     * that is exactly the copy this exists to stop making.
     *
     * <p>From records when the store holds the version — the face base,
     * shared, with the tenant's own on top — and from the carried context
     * otherwise, exactly as before: a tenant with no face, and every caller
     * with no tenant database, are unchanged.
     */
    private Payloads<Object> payloads() {
        Payloads<Object> held = payloads;
        if (held == null) {
            building.lock();
            try {
                held = payloads;
                if (held == null) {
                    held = builtView();
                    payloads = held;
                }
            } finally {
                building.unlock();
            }
        }
        return held;
    }

    /**
     * The view built again from what the store holds now, under the lock a
     * first build takes.
     *
     * <p>Two rebuilds at once — the write that moved a profile, and the round
     * that saw it arrive — could finish in either order, and the second to
     * start found the first one's view in place and kept it, though the first
     * had read the store before the write it was racing. Under the lock, the
     * later rebuild empties and builds after the earlier one has finished, so
     * it reads the store as it is.
     *
     * <p>Emptied first rather than swapped at the end, on purpose. What is
     * built over this store asks it for its view — the version's registrations
     * and the terminology both reach it through {@link #elementPayloads} — and
     * mid-build that has to find nothing rather than the view being replaced.
     * Swapped at the end, a conversion asked for straight after its map was
     * written ran against the view from before the map, every time. A reader
     * meanwhile finds the field empty and waits on the lock for the new view —
     * {@link #refuseIfTooNew} included, which read the bare field, found
     * nothing, and served an object newer than the pack.
     */
    private void rebuildTheView() {
        building.lock();
        try {
            payloads = null;
            payloads();
        } finally {
            building.unlock();
        }
    }

    /**
     * Which version of each of this tenant's profiles the view was built
     * from, by canonical, read before it was built.
     *
     * <p>What makes a snapshot taken from the view safe to keep under a
     * version. A profile can move between a view being built and its
     * definitions being expanded — a write on another thread, a profile
     * arriving through a lane — and a snapshot taken then is what the profile
     * used to say, filed under what it says now. Kept, it is the snapshot
     * every later view is built from for that version, so the tenant stamps
     * and checks against a definition it no longer holds until the profile
     * moves again.
     */
    private volatile Map<String, Long> viewBuiltFrom = Map.of();

    /** The version of each profile this tenant holds now, by canonical. */
    private Map<String, Long> heldProfileVersions() {
        Map<String, Long> held = new java.util.HashMap<>();
        try {
            for (cloud.jengu.dbo.core.api.Held one
                    : FaceBase.inventoryOf(store, "StructureDefinition")) {
                String canonical = FaceBase.canonicalOf(one);
                if (canonical != null) {
                    held.put(canonical, one.versionId());
                }
            }
        } catch (RuntimeException notHeldHere) {
            // A tenant that does not register the type holds no profiles.
        }
        return held;
    }

    /**
     * Whether the view was built from this version of the profile, which is
     * the only version a snapshot taken from it may be kept under.
     */
    private boolean viewIsOf(String canonical, cloud.jengu.dbo.core.api.Held held) {
        return Long.valueOf(held.versionId()).equals(viewBuiltFrom.get(canonical));
    }

    @SuppressWarnings("unchecked")
    private Payloads<Object> builtView() {
        // Read before the build, so a profile that moves during it is found
        // newer than this says and its snapshot is not kept from this view.
        Map<String, Long> from = heldProfileVersions();
        Payloads<Object> held = builtViewOf();
        viewBuiltFrom = Map.copyOf(from);
        return held;
    }

    @SuppressWarnings("unchecked")
    private Payloads<Object> builtViewOf() {
        Payloads<Object> held;
        if (fromTheIndex() != null) {
            held = (Payloads<Object>) (Payloads<?>) fromTheIndex();
            shapesInView = canonicalsOf(profilesForTheView());
        } else if (FaceBase.versionRootIn(store).isPresent()) {
            held = (Payloads<Object>) (Payloads<?>) version.payloadsFor(
                    terms == null ? Terms.NONE : terms, store);
            shapesInView = heldCanonicals(store);
        } else if (terms == null) {
            held = (Payloads<Object>) version.face().require(Payloads.class);
            shapesInView = java.util.Set.of();
        } else {
            // Without the tenant's maps. A map is a program run
            // by a reshape, which is maintenance, and it was being
            // held in the object a tenant serves from for the
            // whole of its life — so a converter nobody had asked
            // to run was resident in every serving process. The
            // conversion view below takes them when a conversion
            // is actually asked for.
            List<String> profiles = profilesForTheView();
            held = (Payloads<Object>) (Payloads<?>)
                    version.payloadsFor(terms, profiles, List.of());
            shapesInView = canonicalsOf(profiles);
        }
        return held;
    }

    /** The view, for the terminology facade that shares this store. */
    Payloads<Object> payloadsView() {
        return payloads();
    }

    ElementPayloads elementPayloads() {
        return (ElementPayloads) (Payloads<?>) payloads();
    }

    /** Every canonical the store holds of the type, from its inventory — names, not bodies. */
    private static java.util.Set<String> heldCanonicals(ObjectStore engine) {
        java.util.Set<String> urls = new java.util.HashSet<>();
        for (cloud.jengu.dbo.core.api.Held held : FaceBase.inventoryOf(engine, "StructureDefinition")) {
            String url = FaceBase.canonicalOf(held);
            if (url != null) {
                urls.add(url);
            }
        }
        return java.util.Set.copyOf(urls);
    }

    /**
     * What a type may be searched by here: the version's own, plus this
     * tenant's. One view, handed to the search compiler and to the capability
     * statement alike — REQ-DBO-SRCH-HONEST-CAPABILITY is the promise that
     * those two can never be given different answers.
     */
    private ParametersInForce inForce() {
        Map<String, List<SearchParameter>> tenants = authoredHere;
        return typeName -> hasNoDefinition(typeName)
                ? List.of(identifierOf(typeName))
                : ElementVersion.union(version.parametersFor(typeName),
                        tenants.getOrDefault(typeName, List.of()));
    }

    /**
     * The one parameter a type with no definition answers by.
     *
     * <p>Made here rather than authored, because a SearchParameter names its
     * {@code base} as a resource type and a base the specification does not
     * know is the same illegality that stops such a type being defined at all
     * — so a tenant could not write this one down even if it wanted to. It is
     * the identity the type already declared, said in the vocabulary search
     * speaks, and it is the whole of what such a type promises: everything
     * else is refused as unsupported rather than answered empty, because an
     * empty result reads as there being nothing to find.
     */
    private static SearchParameter identifierOf(String typeName) {
        SearchParameter parameter = new SearchParameter();
        parameter.setCode("identifier");
        parameter.setName("identifier");
        parameter.setType(org.hl7.fhir.r5.model.Enumerations.SearchParamType.TOKEN);
        parameter.setExpression(typeName + ".identifier");
        return parameter;
    }

    // ------------------------------------------------------------- writing

    /**
     * What one read of a body says about it, the bytes it was read from, and
     * the shape stamp the validation resolved
     * (REQ-DBO-SHAPE-WRITTEN-UNDER-STAMPED).
     */
    record Accepted(String type, byte[] payload, java.util.List<String> shape) {}

    /**
     * The type and the verdict from one read, and the bytes carried to the
     * write so the engine's envelope extraction is that same read
     * (REQ-DBO-VER-ONE-READ-PER-REQUEST).
     */
    Accepted accepted(String resourceJson) {
        return accepted(resourceJson, null);
    }

    /**
     * The same, with a resolver consulted BEFORE the store: a
     * transaction's entries may answer a conditional reference the store
     * cannot — the referent is being created a few lines further down the
     * document — so the bundle path passes its own claims here. A reference
     * neither answers reaches the same refusal it always did, just later.
     */
    Accepted accepted(String resourceJson, ElementReferences.Resolver first) {
        byte[] payload = resourceJson.getBytes(StandardCharsets.UTF_8);
        // Before the parse, because the parse is what refuses such a type. A
        // type this face has no definition for is accepted as it arrived:
        // nothing to validate against, nothing to resolve references in, and
        // no tree to write back — the bytes ARE the record
        // (REQ-DBO-CORE-PAYLOAD-IS-TRUTH, taken at its word rather than as
        // far as FHIR allows).
        String undefined = undefinedTypeOf(payload);
        if (undefined != null) {
            return new Accepted(undefined, payload, java.util.List.of());
        }
        ElementReferences.Resolver resolver = first == null ? this::identified
                : (typeName, query) -> {
                    java.util.Optional<String> inBundle = first.resolve(typeName, query);
                    return inBundle.isPresent() ? inBundle : identified(typeName, query);
                };
        // The write path without the element model, for the tenant that has
        // declared its way out of it.
        //
        // Parsing a document into an Element is the last thing here that needs
        // a worker context, and a worker context is a version's whole
        // definition corpus. Everything else the parse fed turned out to be a
        // reading — the type, the claimed profiles, the engine's own stamp —
        // and the one piece of work was answering a reference that is a
        // question, which JsonReferences does over the bytes.
        //
        // Taken only where the database has ACTUALLY answered, never merely
        // where a type asked it to: if this tenant holds no rows for the type,
        // theDatabaseAlone is empty and the toolchain path runs exactly as it
        // did. A declaration is not a reason to stop checking.
        String saysItIs = typeInBytes(payload);
        if (saysItIs != null && extractedByTheDatabase(saysItIs)) {
            byte[] answered = JsonReferences.resolve(payload, resolver);
            java.util.Optional<List<String>> alone = theDatabaseAlone(saysItIs, answered);
            if (alone.isPresent()) {
                return withoutParsing(saysItIs, answered, alone.get());
            }
            payload = answered;
        }
        Object document = payloads().read(null, payload);
        String type = payloads().typeOf(document);
        // A reference that is a question is answered HERE, in the tree that
        // was already read. Re-reading would be a second read of one
        // payload, and keeping the original bytes would store a document the
        // validator never saw. Composed once, and only when something moved.
        boolean moved = false;
        if (document instanceof org.hl7.fhir.r5.elementmodel.Element element) {
            // The engine's own stamp never enters as content: urn:dbo:shape
            // is re-stated from the store's fact on every serve, so an echoed
            // copy is dropped HERE — before validation litigates an
            // engine-authored extension, and before it pollutes the stored
            // bytes, which stay the author's own claims
            // (REQ-DBO-SHAPE-SERVED-BESIDE-THE-CLAIM).
            for (org.hl7.fhir.r5.elementmodel.Element meta : element.getChildrenByName("meta")) {
                moved |= meta.getChildren().removeIf(child ->
                        "extension".equals(child.getName())
                                && ElementAncestors.SHAPE_URL.equals(
                                        child.getNamedChildValue("url")));
            }
            moved |= ElementReferences.resolve(element, resolver);
        }
        if (moved) {
            payload = payloads().write(document);
        }
        loadClaimedShapesThisTenantHolds(document);
        // Carries what the PARSER could not make sense of as well as what the
        // validator found — an element this face does not define among them.
        // The store took the same position on an unrecognised SEARCH
        // PARAMETER long ago and for the same reason: a caller who believed a
        // filter applied would act on a wider answer than they asked for,
        // while a write kept the element, never validated it, could not
        // search it, and handed it back to the next reader as though it were
        // part of the record.
        //
        // A finding rather than a throw, so somebody else's publication is
        // held-and-warned like any other imperfect arrival while an authored
        // write refuses.
        // Asked BEFORE the toolchain, because asking after is what kept the
        // toolchain running. A declared verdict used to move only which answer
        // was believed while both were still taken — so InstanceValidator, and
        // the version's definitions it reads from, stayed resident for a
        // measurement nobody acted on.
        //
        // What made this safe to do was the check that arrived beside it. Over
        // 258 published definitions the two agree except for five documents,
        // the database refusing nothing the toolchain accepted in any of them
        // — but the corpus carries no document with an element the face does
        // not define, so that refusal was one the measurement could never have
        // seen going missing. dbo.unknown_in answers it now, and the baseline
        // confirms it accuses nothing in 258 correct documents.
        java.util.Optional<List<String>> alone = theDatabaseAlone(type, payload);
        List<String> issues;
        if (alone.isPresent()) {
            issues = new ArrayList<>(alone.get());
        } else {
            issues = new ArrayList<>(payloads().validate(type, document));
        }
        // What a type told to keep what it cannot read does with it.
        //
        // Subtracted from the same producer's own list rather than matched on
        // the words, so a reworded sentence cannot quietly change which
        // findings are dropped. Said once per type: silence would read as a
        // document that arrived clean, and what this tenant has accepted is a
        // document carrying an element nothing here can search, validate or
        // convert — which is a thing to know about a feed, not a thing to
        // discover from a reader.
        if (keepsWhatItCannotRead(type)) {
            List<String> unknown = alone.isPresent()
                    ? unknownSaidByTheDatabase(type, payload)
                    : (document instanceof org.hl7.fhir.r5.elementmodel.Element parsed
                            ? ElementPayloads.unknownElementsIn(parsed) : List.of());
            if (!unknown.isEmpty()) {
                issues.removeAll(unknown);
                if (keptUnknown.add(type)) {
                    LOG.info("a {} arrived carrying {} element(s) this face does not define, "
                            + "and this type is declared to keep them: they are stored, "
                            + "returned, and answerable by nothing", type, unknown.size());
                }
            }
        }
        // The ordering rule's own door (REQ-DBO-SHAPE-UNPARSEABLE-VERSION-
        // REFUSED): dbo's pack is data, so "refused at pack load" means
        // refused HERE, when a shape arrives. A version whose leading
        // segment is not an integer has no major to order by — accepting it
        // would plant a stamp no bound can ever match, discovered
        // mid-migration instead of now. Joined to the validation issues so a
        // replicated copy is warned-and-held like any other finding while an
        // authored write refuses.
        if ("StructureDefinition".equals(type)
                && document instanceof org.hl7.fhir.r5.elementmodel.Element sd) {
            String declared = sd.getNamedChildValue("version");
            if (declared != null && !declared.isBlank()
                    && !declared.split("\\.", 2)[0].matches("[0-9]+")) {
                issues = new java.util.ArrayList<>(issues);
                issues.add("version '" + declared + "' has no leading integer major — "
                        + "the ordering rule compares majors, and a shape without one "
                        + "would stamp objects no version bound can ever match");
            }
        }
        // A parameter this store could never evaluate, refused where a person
        // is standing. The version's own are evaluable by construction and a
        // test holds that; a tenant's expression is arbitrary input, and the
        // only alternative to refusing it here is a reindex failing later
        // about a document nobody is watching. Joined to the findings rather
        // than thrown, so a replicated copy is held-and-warned like any other
        // arrival while an authored write refuses.
        if (SEARCH_PARAMETER.equals(type)) {
            Object parameter = Json.parse(new String(payload, StandardCharsets.UTF_8));
            String expression = Json.str(parameter, "expression");
            java.util.Optional<String> why = version.whyNotEvaluable(
                    elementPayloads().context(), expression);
            if (why.isPresent()) {
                issues = new java.util.ArrayList<>(issues);
                issues.add("the expression cannot be evaluated, so this parameter would be "
                        + "stored and then never answer anything: " + why.get());
            } else {
                // Evaluable is the weaker question. What decides whether this
                // store can answer by a parameter is whether it compiles to
                // something the database selects with — and an expression can
                // be perfectly evaluable and still use a construct the
                // compiler cannot express. Refused here, where the author is
                // standing, rather than accepted and found not to answer.
                issues = alsoWhatWillNotCompile(parameter, expression, issues);
            }
        }
        // Only where both answered. A type the database decided alone has no
        // second answer to compare against, and counting it as agreement
        // would be the tally reporting its own silence as a result.
        if (alone.isEmpty()) {
            takenBesideTheToolchain(type, payload, issues);
        }
        // Whose answer decides, where the tenant has said. The comparison
        // above still runs and is still counted: what a declared verdict
        // moves is the decision, not the measurement, so a tenant that
        // switched a type can still see what the two made of every write —
        // and would see a divergence appear rather than infer one from
        // traffic. Letting the loaded specification go is a further step,
        // and it is the one that stops asking the toolchain at all.
        // Asked above, before the toolchain ran. What is left here is the
        // types that did not declare it, whose answer is the toolchain's and
        // always was.

        if (!issues.isEmpty()) {
            if (!authoredElsewhere(type)) {
                throw new ValidationFailedException(type, issues);
            }
            // Held, and said out loud. Silence would read as cleanliness, and
            // the point of accepting this is that somebody can still see what
            // arrived imperfect — including the authority that published it.
            LOG.warn("accepted with findings: type={} identity={} findings={} first={}",
                    type, identityFor(type, document), issues.size(), issues.get(0));
        }
        return new Accepted(type, payload, payloads().writtenUnder(document));
    }

    /**
     * Whether this type's content is somebody else's publication, replicated.
     *
     * <p>A type nothing declares is NOT treated as replicated: an unknown type
     * has no handling to consult, and defaulting to the permissive answer would
     * turn a missing declaration into a silently unvalidated write.
     */
    private boolean authoredElsewhere(String typeName) {
        return types.stream()
                .filter(t -> t.typeName().equals(typeName))
                .findFirst()
                .map(t -> t.handling().authoredElsewhere())
                .orElse(false);
    }

    /** Whatever names this document in a log line — its url, or its id. */
    private String identityFor(String typeName, Object document) {
        try {
            String url = version.canonicalUrlOf(document);
            if (url != null && !url.isBlank()) {
                return url;
            }
        } catch (RuntimeException e) {
            // not a canonical type, or no url on it: the id will do
        }
        return document instanceof org.hl7.fhir.r5.elementmodel.Element element
                ? String.valueOf(element.getNamedChildValue("id")) : "(unnamed)";
    }

    /**
     * The face answering conditional references for a caller that is not the
     * accept path — the configuration door applying a declared set.
     *
     * <p>The same rewriting the authored path does, and the same refusal when
     * nothing answers: a declaration pointing at a reference nobody can
     * resolve fails the apply naming it, rather than landing as a question
     * that every later reader has to recognise as one.
     */
    @Override
    public byte[] resolved(byte[] payload, cloud.jengu.dbo.core.face.ReferenceResolution.Resolver
            offered) {
        // Before the parse, for the reason accepted(..) gives above it: the
        // parse is what refuses such a type, so a guard placed after it never
        // runs. A type this face has no definition for is answered by
        // returning what arrived — nothing to resolve references in, no tree
        // to write back, and no conditional reference it could have carried.
        if (undefinedTypeOf(payload) != null) {
            return payload;
        }
        Object document = payloads().read(null, payload);
        if (!(document instanceof org.hl7.fhir.r5.elementmodel.Element element)) {
            // Parsed, and not into a tree this can walk.
            return payload;
        }
        boolean moved = ElementReferences.resolve(element, (typeName, query) -> {
            java.util.Optional<String> offeredId = offered.resolve(typeName, query);
            return offeredId.isPresent() ? offeredId : identified(typeName, query);
        });
        return moved ? payloads().write(document) : payload;
    }

    @Override
    public byte[] named(byte[] payload, cloud.jengu.dbo.core.face.ReferenceResolution.Naming each) {
        // Guarded as resolved(..) is, for the same reason.
        if (undefinedTypeOf(payload) != null) {
            return payload;
        }
        Object document = payloads().read(null, payload);
        if (!(document instanceof org.hl7.fhir.r5.elementmodel.Element element)) {
            return payload;
        }
        return ElementReferences.name(element, each::name) ? payloads().write(document) : payload;
    }

    /**
     * What a conditional reference points at, by the type's own identity.
     *
     * <p>Held to the same rule as a conditional create
     * (REQ-DBO-CORE-IDENTITY-KEYED-CONDITIONALS): a reference may ask by the
     * identity a type is claimed under, never by general search. A store that
     * resolved references by arbitrary criteria would make a write's meaning
     * depend on what else happens to match today.
     *
     * <p>Several matches refuse rather than choose. Which one is the writer's
     * to say, and picking here would attach the record to the wrong subject —
     * the failure a conditional reference is used to avoid.
     */
    java.util.Optional<String> identified(String typeName, String query) {
        // Ids alone: resolving which record a conditional write lands on is part of the write, not a read of it.
        List<String> found = store.idsOf(typeName, java.util.List.of(identityOf(typeName, query)));
        if (found.size() > 1) {
            throw new IllegalArgumentException("the reference '" + typeName + "?" + query
                    + "' matches " + found.size() + " records — which one is the writer's to "
                    + "say, and choosing here would attach this to the wrong one");
        }
        return found.stream().findFirst();
    }

    /**
     * The identity a conditional names, parsed the one way: the bundle
     * path keys its own entries' claims by exactly this, so a reference and
     * the entry it points at agree on what the identity IS however the query
     * spells it.
     */
    cloud.jengu.dbo.core.api.Identifier identityOf(String typeName, String query) {
        java.util.Map<String, String> condition = conditionOf(typeName, query);
        java.util.Map.Entry<String, String> only = condition.entrySet().iterator().next();
        cloud.jengu.dbo.core.api.Identifier identifier = switch (only.getKey()) {
            case "identifier" -> {
                int pipe = only.getValue().indexOf('|');
                if (pipe <= 0 || pipe == only.getValue().length() - 1) {
                    throw new IllegalArgumentException("a conditional reference's identifier "
                            + "must be system|value: " + only.getValue());
                }
                yield new cloud.jengu.dbo.core.api.Identifier(only.getValue().substring(0, pipe),
                        only.getValue().substring(pipe + 1));
            }
            case "url" -> new cloud.jengu.dbo.core.api.Identifier(
                    cloud.jengu.dbo.core.api.Identifier.CANONICAL_SYSTEM, only.getValue());
            default -> throw new IllegalArgumentException("a reference may ask by the identity "
                    + "its type is claimed under (identifier=, url=), not by '" + only.getKey()
                    + "' — a write whose meaning depends on general search means something "
                    + "different tomorrow");
        };
        return identifier;
    }

    /** The one condition a conditional reference may carry. */
    private static java.util.Map<String, String> conditionOf(String typeName, String query) {
        java.util.Map<String, String> condition = new java.util.LinkedHashMap<>();
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                condition.put(
                        java.net.URLDecoder.decode(pair.substring(0, equals),
                                StandardCharsets.UTF_8),
                        java.net.URLDecoder.decode(pair.substring(equals + 1),
                                StandardCharsets.UTF_8));
            }
        }
        if (condition.size() != 1) {
            throw new IllegalArgumentException("the reference '" + typeName + "?" + query
                    + "' must ask by exactly one identity condition, got: "
                    + condition.keySet());
        }
        return condition;
    }

    @Override
    public PutResult create(String resourceJson) {
        Accepted accepted = accepted(resourceJson);
        PutResult result = store.put(PutRequest.create(accepted.type(), accepted.payload()).stamped(accepted.shape()));
        rebuiltIfShapesMoved(accepted.type());
        return result;
    }

    @Override
    public PutResult update(String id, Long expectedVersion, String resourceJson) {
        Accepted accepted = accepted(resourceJson);
        PutResult result = store.put(
                new PutRequest(accepted.type(), id, expectedVersion, accepted.payload())
                        .stamped(accepted.shape()));
        rebuiltIfShapesMoved(accepted.type());
        return result;
    }

    /**
     * FHIR conditional create (If-None-Exist). Per
     * REQ-DBO-CORE-IDENTITY-KEYED-CONDITIONALS the condition must be the type's
     * primary identity: a search that is not an identity would make the answer
     * depend on a race.
     */
    @Override
    public PutResult conditionalCreate(String resourceJson, Map<String, String> condition) {
        Accepted accepted = accepted(resourceJson);
        PutResult result = store.putIfAbsent(identityOf(condition),
                PutRequest.create(accepted.type(), accepted.payload()).stamped(accepted.shape()));
        // Like its three neighbours, and for the same reason: a shape that
        // lands here is a shape the view has to know about. This door is the
        // one that publishes a definition BY CANONICAL URL — the face's own
        // vocabulary and anything identity-keyed arrive through it — so it was
        // the likeliest of the four to carry a StructureDefinition and the
        // only one that said nothing.
        //
        // Conditioned on `created` where the others are unconditional, because
        // this is the only door that can decline to write: a condition that
        // matched changed nothing, and rebuilding a view over what it already
        // holds is work with no reader.
        if (result.created()) {
            rebuiltIfShapesMoved(accepted.type());
        }
        return result;
    }

    /**
     * Conditional update: absent it is created, present it is replaced.
     *
     * <p>R4 says several matches answer 412. Under the identity-only rule that
     * cannot arise: an identity resolves through a unique index, so a
     * condition either names one object or none. The branch is absent because
     * the state is, not because it is unhandled.
     */
    @Override
    public PutResult conditionalUpdate(String resourceJson, Map<String, String> condition) {
        Accepted accepted = accepted(resourceJson);
        PutResult result = store.putConditional(identityOf(condition),
                PutRequest.create(accepted.type(), accepted.payload()).stamped(accepted.shape()));
        rebuiltIfShapesMoved(accepted.type());
        return result;
    }

    /** The identity a conditional write is keyed on, and nothing else. */
    private static IdentityRef identityOf(Map<String, String> condition) {
        if (condition.size() != 1) {
            throw new IllegalArgumentException(
                    "a conditional write requires exactly one identity condition, got: "
                            + condition.keySet());
        }
        Map.Entry<String, String> only = condition.entrySet().iterator().next();
        return switch (only.getKey()) {
            case "identifier" -> {
                int pipe = only.getValue().indexOf('|');
                if (pipe <= 0 || pipe == only.getValue().length() - 1) {
                    throw new IllegalArgumentException(
                            "conditional identifier must be system|value: " + only.getValue());
                }
                yield IdentityRef.identifier(only.getValue().substring(0, pipe),
                        only.getValue().substring(pipe + 1));
            }
            case "url" -> IdentityRef.canonical(only.getValue());
            default -> throw new IllegalArgumentException(
                    "a conditional write accepts only identity conditions (identifier=, url=), got: "
                            + only.getKey());
        };
    }

    /**
     * Conditional upsert of a canonical artifact by its url.
     *
     * <p>Not on the facade: a canonical resource is one whose identity is its
     * {@code url}, and the caller that writes one — terminology ingest — knows
     * that about it. A caller that does not know cannot use this correctly.
     */
    public PutResult putCanonical(String resourceJson) {
        Accepted accepted = accepted(resourceJson);
        Object document = payloads().read(null, accepted.payload());
        String url = version.canonicalUrlOf(document);
        return store.putConditional(IdentityRef.canonical(url),
                PutRequest.create(accepted.type(), accepted.payload()).stamped(accepted.shape()));
    }

    @Override
    public void delete(String typeName, String id, Long expectedVersion) {
        store.delete(typeName, id, expectedVersion);
    }

    // ------------------------------------------------------------- reading

    /**
     * Rendered rather than served raw: the payload is the truth and carries no
     * id, so a direct read would hand back a resource the client cannot
     * reference — while the same object in a search hit has one.
     */
    @Override
    public String read(String typeName, String id) {
        return store.get(typeName, id).map(this::rendered).orElse(null);
    }

    @Override
    public ReadResult readForServing(String typeName, String id) {
        return store.get(typeName, id)
                .map(o -> new ReadResult(rendered(o), o.versionId(), o.lastUpdated()))
                .orElse(null);
    }

    /**
     * One version, as it stood.
     *
     * <p>Read from the history the type already keeps rather than from a
     * store of its own: a version this face could serve and the engine could
     * not list would be two accounts of what happened. It also means the
     * governance is the history read's — the audience check, the reach check
     * and the access entry all happen once, where they happen for the bundle.
     *
     * <p><b>The version that deleted it is a version.</b> A tombstone is a
     * row in the history like any other, so it is found here and answered as
     * gone rather than as missing; rendering it would be this store
     * inventing a document for the moment a record stopped having one.
     */
    @Override
    public VersionRead versionForServing(String typeName, String id, long versionId) {
        for (StoredObject stored : store.history(typeName, id)) {
            if (stored.versionId() != versionId) {
                continue;
            }
            return stored.deleted()
                    ? new VersionRead(null, stored.versionId(), stored.lastUpdated(), true)
                    : new VersionRead(rendered(stored), stored.versionId(),
                            stored.lastUpdated(), false);
        }
        return null;
    }

    /**
     * Refuses an object written under a shape newer than the pack carries
     * (REQ-DBO-SHAPE-NEWER-DATA-REFUSED).
     *
     * <p>At the SERVING seam rather than at ingress, and deliberately: the
     * accept path strips and re-stamps, so an authored write cannot carry a
     * newer stamp, while the paths that can — sync apply, restore — bypass
     * the face entirely and must not grow pack knowledge. Every arrival path
     * converges here, so one rule in one place covers all of them, including
     * the ones not yet invented.
     *
     * <p>Too-new data may therefore be STORED; it may not be read. That is
     * honest rather than lax: the stock is countable in the inventory and
     * cleared by upgrading the pack or converting it, and nothing silently
     * operates on it in the meantime.
     */
    private void refuseIfTooNew(StoredObject stored) {
        if (stored.shape() == null) {
            return;
        }
        // The view, waited for while it is being rebuilt. Read as a bare
        // field, a rebuild in progress looked like no view at all and the
        // object was served; empty for good only where nothing reads the
        // view, and then there is no pack here to judge a stamp against.
        Object view = payloads;
        if (view == null && !nothingHereReadsTheView()) {
            view = payloads();
        }
        if (!(view instanceof ElementPayloads pack)) {
            return;
        }
        for (String entry : stored.shape()) {
            int bar = entry.lastIndexOf('|');
            if (bar <= 0) {
                continue;
            }
            String profile = entry.substring(0, bar);
            String stamped = entry.substring(bar + 1);
            String declared = pack.declaredVersionOf(profile);
            // A shape the pack no longer carries is not a conflict — the
            // stamp outlives its pack. Only a pack that declares an
            // OLDER major than the stamp is one.
            if (declared != null && majorOf(stamped) > majorOf(declared)) {
                throw new cloud.jengu.dbo.core.api.ShapeTooNewException(
                        stored.typeName(), stored.id(), profile, stamped, declared);
            }
        }
    }

    /** A version's leading major, or -1 when it has none to compare. */
    private static int majorOf(String version) {
        String major = version == null ? "" : version.split("\\.", 2)[0];
        return major.matches("[0-9]+") ? Integer.parseInt(major) : -1;
    }

    /**
     * The type this document declares, when the tenant declared that type as
     * one the face has no definition for — and null otherwise, which is every
     * ordinary write.
     *
     * <p>Read out of the JSON rather than through the toolchain, because the
     * toolchain is what cannot read it. A document with no {@code resourceType}
     * is nobody's here: such a type may omit it, but then nothing says which
     * of the tenant's types it is, and guessing from the shape would be this
     * store deciding what somebody's declaration is.
     */
    private String undefinedTypeOf(byte[] payload) {
        String declared;
        try {
            declared = org.hl7.fhir.utilities.json.parser.JsonParser
                    .parseObject(new java.io.ByteArrayInputStream(payload))
                    .asString("resourceType");
        } catch (Exception notEvenJson) {
            return null;
        }
        return declared != null && hasNoDefinition(declared) ? declared : null;
    }

    /** Whether the tenant declared this type as one the face does not define. */
    private boolean hasNoDefinition(String typeName) {
        return types.stream().anyMatch(t -> t.typeName().equals(typeName)
                && t.definition() == cloud.jengu.dbo.fhir.common.FhirTypeConfig
                        .Definition.NONE);
    }

    private String rendered(StoredObject stored) {
        refuseIfTooNew(stored);
        if (hasNoDefinition(stored.typeName())) {
            // Verbatim. Rendering injects an id and a meta into the document,
            // which for somebody else's declaration would be this store
            // writing into it — and the reader wants back what was written,
            // byte for byte, because that is the whole reason for holding it
            // as itself rather than inside a Basic.
            return new String(stored.payload(), StandardCharsets.UTF_8);
        }
        return new String(ElementAncestors.rendered(stored.payload(),
                stored.id(), stored.versionId(), null, stampsFor(stored)), StandardCharsets.UTF_8);
    }

    /**
     * The engine's claims about this record, for {@code meta}: the
     * upstream a streamed copy came from, and the handling class the tenant
     * declared for its type — which is the classification a reader is being
     * governed by and was, until now, never told.
     */
    private ElementAncestors.Stamps stampsFor(StoredObject stored) {
        return new ElementAncestors.Stamps(
                ElementAncestors.sourceUri(stored.origin()),
                handlingWireFor(stored.typeName()),
                stored.shadowing() != null ? ElementAncestors.SHADOWS : null,
                stored.shape());
    }

    private String handlingWireFor(String typeName) {
        return types.stream()
                .filter(t -> t.typeName().equals(typeName))
                .findFirst()
                .map(t -> t.handling().wire())
                .orElse(null);
    }

    /**
     * A written profile takes effect at once, for this tenant only.
     *
     * <p>Rebuilt from the write rather than from a timer or a global refresh:
     * the tenant that changed its shapes is the tenant whose view moves, and
     * nobody else pays for it. The shared per-version context — seconds to
     * build — is untouched; what is rebuilt is the copy over it, which costs
     * about a tenth of a second.
     *
     * <p>A profile the tenant just wrote and cannot be snapshotted leaves the
     * view as it was and says so, rather than dropping the tenant's whole
     * validation on the floor over one bad document.
     */
    @SuppressWarnings("unchecked")
    /**
     * Rebuild because somebody else wrote a profile here.
     *
     * <p>Unconditional where {@link #rebuiltIfShapesMoved} is conditional: the
     * caller has already established that a StructureDefinition moved, and it
     * knows things this facade cannot see — a sync lane's write, a restore.
     */
    @Override
    public void shapesChanged() {
        rebuiltIfShapesMoved("StructureDefinition");
    }

    /**
     * The type a tenant authors its own search parameters as.
     *
     * <p>An ordinary canonical resource. A tenant that does not serve it has
     * authored none and never can, so the whole of this is skipped for it —
     * which is nearly every tenant.
     */
    private static final String SEARCH_PARAMETER = "SearchParameter";

    /**
     * A tenant has authored, changed or withdrawn a search parameter.
     *
     * <p>What happens is the whole of REQ-DBO-SRCH-CUSTOM-PARAMETERS: the
     * affected types are re-registered so extraction knows the new expression,
     * every existing row is rebuilt so the answer covers the tenant's history
     * rather than only what arrived since, the declared index is created on the
     * way through, and only then does the parameter start being advertised and
     * accepted.
     *
     * <p>That order is the honest one and it is not free — a large type is a
     * real reindex, which is why this is called from a round that can report
     * how long it took rather than from the write that caused it. The
     * alternative sequencing advertises a parameter that answers about a
     * fraction of the data, and a search that quietly omits most of the
     * matches is worse than one that refuses.
     *
     * <p>Unconditional, like {@link #shapesChanged()}: the caller has already
     * established that a SearchParameter moved, and it can see paths this
     * facade cannot — a lane's write, a restore, a zone's replication.
     *
     * @return how many objects were reindexed, across every affected type
     */
    @Override
    public int searchParametersChanged() {
        if (types.stream().noneMatch(t -> SEARCH_PARAMETER.equals(t.typeName()))) {
            return 0;
        }
        Map<String, List<SearchParameter>> authored = new java.util.LinkedHashMap<>();
        for (StoredObject stored : everyParameterHeld()) {
            if (publishedWithTheVersion(stored)) {
                continue; // the package's own, its examples among them: they author nothing here
            }
            SearchParameter parameter = readParameter(stored);
            if (parameter == null) {
                continue;
            }
            for (String base : basesOf(stored)) {
                // A parameter the version already carries, with the same
                // code and expression, is extracted already: it authors
                // nothing. A face root stores the version's own parameters as
                // records, and counting those as authored reindexed every
                // definition it holds on its first round — minutes, during
                // which the reconciler served no other tenant.
                if (types.stream().anyMatch(t -> t.typeName().equals(base))
                        && !codesOf(version.parametersFor(base)).containsAll(
                                codesOf(List.of(parameter)))) {
                    authored.computeIfAbsent(base, ignored -> new ArrayList<>()).add(parameter);
                }
            }
        }
        int rebuilt = 0;
        // Every type this tenant serves, not only the ones with parameters
        // now: a withdrawn parameter has to take its extraction with it, and a
        // type that dropped to none is exactly the case a loop over the new
        // map would skip.
        Set<String> touched = new java.util.LinkedHashSet<>(authored.keySet());
        touched.addAll(authoredHere.keySet());
        for (String typeName : touched) {
            List<SearchParameter> mine = authored.getOrDefault(typeName, List.of());
            if (codesOf(mine).equals(codesOf(authoredHere.getOrDefault(typeName, List.of())))) {
                continue; // this type's set is what it already was
            }
            cloud.jengu.dbo.core.api.TypeRegistration current = store.registrationOf(typeName);
            rebuilt += store.reindexUnder(new cloud.jengu.dbo.core.api.TypeRegistration(
                    current.typeName(), current.domain(), current.identityClass(),
                    current.identitySystems(), current.handling(),
                    version.extractor(typeName,
                            current.identityClass()
                                    == cloud.jengu.dbo.core.api.IdentityClass.CANONICAL,
                            mine, this::elementPayloads, this::compiledParameters),
                    ElementVersion.indexesFor(ElementVersion.union(
                            version.parametersFor(typeName), mine)),
                    current.payloadVersion()));
            LOG.info("tenant search parameters changed: type={} authored={} reindexed={}",
                    typeName, codesOf(mine), rebuilt);
        }
        // Published last: until here the parameter is neither advertised nor
        // accepted, which is the only state in which the statement and the
        // surface agree.
        authoredHere = Map.copyOf(authored);
        compileParametersHeld();
        return rebuilt;
    }

    /**
     * What the compiler makes of an authored parameter, as a finding.
     *
     * <p>Checked against every type the parameter says it is about, because a
     * path is compiled for a type: an expression can select cleanly on one
     * resource and name a field another has never had.
     */
    private java.util.List<String> alsoWhatWillNotCompile(Object document, String expression,
            java.util.List<String> issues) {
        String kind = Json.str(document, "type");
        if (!cloud.jengu.dbo.definitions.DefinitionParameter.extractable(kind)) {
            return issues; // not taken apart by this store at all, here or anywhere
        }
        java.util.List<String> found = issues;
        for (String base : Json.strings(document, "base")) {
            if (types.stream().noneMatch(t -> t.typeName().equals(base))) {
                continue; // about a type this tenant does not serve
            }
            ExpressionPaths.Selection selection = ExpressionPaths.selection(expression, base);
            if (selection.paths().isEmpty()) {
                found = new java.util.ArrayList<>(found);
                found.add("the expression does not compile to anything this store can select "
                        + "with, so the parameter would be stored and answer nothing about "
                        + base + ": "
                        + (selection.why() == null ? "no path was produced" : selection.why()));
            }
        }
        return found;
    }

    /**
     * Compiles every way this tenant can be asked after a record, into rows.
     *
     * <p>The same move the elements and the invariants get, for the same
     * reason: the answer never changes while the definition stands, and what
     * will run it is a database. What a type can be asked is the version's
     * own parameters and whatever this tenant has authored, so the rows are
     * the union — and replaced whole, because a parameter withdrawn has to
     * stop answering and "not in the set" is the simplest way to say that.
     *
     * <p>What does not compile is held saying so rather than dropped. A
     * parameter with no path is not a search that matches nothing; it is a
     * search this store cannot run, and the two are indistinguishable to
     * anybody reading an empty result.
     */
    /**
     * Every search parameter the tenant holds, page by page. A plain select stops at its default hundred, and a
     * tenant taking its version's parameters from a face root holds more than a thousand: one it took from a
     * dependency besides sorted past the hundredth and was never put in force, while everything looked healthy.
     */
    private List<StoredObject> everyParameterHeld() {
        List<StoredObject> held = new ArrayList<>();
        cloud.jengu.dbo.core.api.Criteria every = cloud.jengu.dbo.core.api.Criteria.of(SEARCH_PARAMETER).limit(500);
        String cursor = null;
        do {
            cloud.jengu.dbo.core.api.feed.FeedChunk<StoredObject> chunk = store.page(every, cursor);
            held.addAll(chunk.items());
            cursor = chunk.drained() ? null : chunk.nextCursor();
        } while (cursor != null);
        return held;
    }

    private void compileParametersHeld() {
        List<cloud.jengu.dbo.definitions.DefinitionParameter> compiled = new ArrayList<>();
        for (FhirTypeConfig type : types) {
            String typeName = type.typeName();
            for (SearchParameter parameter : ElementVersion.union(
                    version.parametersFor(typeName),
                    authoredHere.getOrDefault(typeName, List.of()))) {
                compiled.add(compiledFrom(typeName, parameter));
            }
        }
        definitions.replaceParameters(compiled);
    }

    /** One parameter, as this store would run it. */
    private static cloud.jengu.dbo.definitions.DefinitionParameter compiledFrom(
            String typeName, SearchParameter parameter) {
        String kind = parameter.hasType() ? parameter.getType().toCode() : null;
        String expression = parameter.getExpression();
        // Kept even where the parameter cannot be run: the row says why, and
        // the name is how a dependent is sent the record it was compiled from.
        String canonical = parameter.hasUrl() ? parameter.getUrl() : null;
        if (!cloud.jengu.dbo.definitions.DefinitionParameter.extractable(kind)) {
            return new cloud.jengu.dbo.definitions.DefinitionParameter(
                    parameter.getCode(), typeName, kind, expression, List.of(), null,
                    kind + " values are not taken apart by this store, here or anywhere else",
                    canonical);
        }
        ExpressionPaths.Selection selection = ExpressionPaths.selection(expression, typeName);
        return new cloud.jengu.dbo.definitions.DefinitionParameter(
                parameter.getCode(), typeName, kind, expression,
                selection.paths(), selection.predicate(), selection.why(), canonical);
    }

    private static Set<String> codesOf(List<SearchParameter> parameters) {
        Set<String> codes = new java.util.TreeSet<>();
        parameters.forEach(p -> codes.add(p.getCode() + "=" + p.getExpression()));
        return codes;
    }

    /** The types a stored parameter says it is about. */
    private List<String> basesOf(StoredObject stored) {
        return Json.strings(Json.parse(new String(stored.payload(), StandardCharsets.UTF_8)),
                "base");
    }

    /**
     * One stored parameter as the extraction engine needs it.
     *
     * <p>Read off the JSON rather than through the element model, because the
     * fields that matter — code, type, expression — are spelled the same in
     * every version this store serves, while the typed model is R5's. A
     * conversion here would be a whole converter chain to read four strings.
     *
     * <p>Null for one this store cannot use, said out loud. The door refuses an
     * unevaluable expression, but a parameter can arrive without passing a
     * door: replicated from a zone, restored from an archive, applied by a
     * lane. Dropping it silently would leave a tenant holding a definition
     * that does nothing, with nothing anywhere saying why.
     */
    /**
     * Whether a stored parameter is one the FHIR package publishes, by its canonical: the version's own, which
     * extraction already uses, and the package's examples and built-in {@code _} parameters, which no tenant wrote.
     * Read whole now that every parameter is read, these put HL7's examples in force on a tenant's patients.
     */
    private static boolean publishedWithTheVersion(StoredObject stored) {
        String url = optional(Json.parse(new String(stored.payload(), StandardCharsets.UTF_8)), "url");
        return url != null && url.startsWith("http://hl7.org/fhir/SearchParameter/");
    }

    /** A field's text, or null where the record does not say it. */
    private static String optional(Object node, String field) {
        Object value = node instanceof Map<?, ?> fields ? fields.get(field) : null;
        return value == null ? null : String.valueOf(value);
    }

    private SearchParameter readParameter(StoredObject stored) {
        Object node = Json.parse(new String(stored.payload(), StandardCharsets.UTF_8));
        String code = optional(node, "code");
        String expression = optional(node, "expression");
        String type = optional(node, "type");
        if (expression == null && code != null && type != null) {
            // Nothing to extract: the version's own composite and special parameters are defined so. Not a fault.
            return null;
        }
        if (code == null || code.startsWith("_") || type == null) {
            LOG.warn("a stored SearchParameter names no usable code or type and is not in "
                    + "force: id={} code={} type={}", stored.id(), code, type);
            return null;
        }
        java.util.Optional<String> why = version.whyNotEvaluable(elementPayloads().context(), expression);
        if (why.isPresent()) {
            LOG.warn("a stored SearchParameter is not evaluable and is not in force: "
                    + "id={} code={} reason={}", stored.id(), code, why.get());
            return null;
        }
        org.hl7.fhir.r5.model.Enumerations.SearchParamType kind;
        try {
            kind = org.hl7.fhir.r5.model.Enumerations.SearchParamType.fromCode(type);
        } catch (Exception unknownType) {
            LOG.warn("a stored SearchParameter declares an unknown type and is not in force: "
                    + "id={} code={} type={}", stored.id(), code, type);
            return null;
        }
        SearchParameter parameter = new SearchParameter();
        parameter.setCode(code);
        parameter.setExpression(expression);
        parameter.setType(kind);
        return parameter;
    }

    /** A converter arriving out of band — a sync lane's write, a restore. */
    public void convertersChanged() {
        rebuiltIfShapesMoved("StructureMap");
    }

    private void rebuiltIfShapesMoved(String typeName) {
        // A converter moving matters exactly as much as a shape moving: a map
        // written into the pack must take effect without a restart, or a
        // reshape answers "no converter" about one the tenant is holding
        // (found by the test, not by review).
        if (terms == null
                || !("StructureDefinition".equals(typeName) || "StructureMap".equals(typeName))) {
            return;
        }
        // And not at all where nothing would read it.
        //
        // The point of building eagerly is to say NOW that a profile is
        // broken, rather than on somebody's write. Where every type this
        // tenant declares is judged and extracted by the database, no write
        // will ever consult this view — so building it says nothing anybody
        // was going to be told, and builds a version's whole definition
        // corpus to say it.
        if (nothingHereReadsTheView()) {
            payloads = null;
            return;
        }
        try {
            rebuildTheView(); // built now, so a broken profile is said now rather than on somebody's write
        } catch (RuntimeException e) {
            throw new cloud.jengu.dbo.fhir.common.ValidationFailedException("StructureDefinition",
                    List.of("the profile was stored, and this tenant's validation still uses "
                            + "the shapes it had: " + e.getMessage()));
        }
        if ("StructureDefinition".equals(typeName)) {
            // After the view, not before: a profile that states only what it
            // changes is snapshotted by the view against the base it derives
            // from, and expanding it before that would expand the handful of
            // elements its author happened to mention.
            expandDefinitionsHeld();
        }
    }

    /**
     * Ask the database what it makes of this write, and act on none of it
     * (REQ-DBO-VAL-THE-DATABASE-ANSWER-IS-ADVISORY-UNTIL-IT-IS-NOT).
     *
     * <p>Nothing here changes what the caller is told. The verdict is the
     * toolchain's, and what this adds is the one measurement that says
     * whether it could stop being: on real writes, with real profiles and
     * this tenant's own terminology, do the two answer alike?
     *
     * <p>Against the same definitions the toolchain used — the type itself,
     * and the profiles the document claims — so a disagreement is about the
     * checking rather than about which rules were checked. Where this tenant
     * holds no expanded rows for any of them there is nothing to compare, and
     * that is counted as itself rather than as the database finding nothing.
     *
     * <p>It cannot fail a write. A comparison that throws is counted and
     * swallowed, because a store that refused a correct document because a
     * measurement broke would be worse than one that measures nothing.
     */
    private void takenBesideTheToolchain(String type, byte[] payload, List<String> issues) {
        if (definitions == null) {
            return;
        }
        try {
            List<String> against = new ArrayList<>();
            definitions.theTypeItself(type).ifPresent(against::add);
            against.addAll(claimedIn(payload));
            long found = 0;
            boolean held = false;
            for (String profile : against) {
                java.util.OptionalLong issuesThere = definitions.issuesUnder(payload, profile);
                if (issuesThere.isPresent()) {
                    held = true;
                    found += issuesThere.getAsLong();
                }
            }
            if (!held) {
                advisory.notHeld();
                return;
            }
            if (issues.isEmpty() == (found == 0)) {
                advisory.agreed();
                return;
            }
            if (advisory.diverged(type, !issues.isEmpty())) {
                // Once per type, and counts only: what provoked it is a
                // document, and a document here is somebody.
                LOG.info("the database and the toolchain disagree about a {}: theToolchain={} "
                        + "theDatabase={} — the toolchain's verdict is the one that was used",
                        type, issues.size(), found);
            }
        } catch (RuntimeException measurementBroke) {
            advisory.failed();
            LOG.warn("taking the database's answer beside the toolchain's failed, and the "
                    + "write was unaffected: {}", measurementBroke.getMessage());
        }
    }

    /**
     * Whether the database alone may judge this write, asked BEFORE the
     * toolchain is run.
     *
     * <p>The order is the whole of it. A declared verdict used to move which
     * answer was believed while both were still taken, so the validator — and
     * the version's definitions it reads from — stayed resident for a
     * measurement nobody acted on. Asking first means a type that has said the
     * database decides, and whose definitions this tenant actually holds, is
     * judged without the toolchain being run at all.
     *
     * <p>Empty when the database cannot answer: the type has not declared it,
     * this store keeps no definitions, the canonical is unknown here, or no
     * rows are held for it. Then the toolchain runs exactly as before — a
     * declaration is not a reason to stop checking, and nothing to judge
     * against is not the same as nothing wrong.
     */
    private java.util.Optional<List<String>> theDatabaseAlone(String type, byte[] payload) {
        FhirTypeConfig declared = types.stream()
                .filter(t -> t.typeName().equals(type)).findFirst().orElse(null);
        if (declared == null
                || declared.verdict() != FhirTypeConfig.Verdict.THE_DATABASE
                || definitions == null) {
            return java.util.Optional.empty();
        }
        java.util.Optional<String> canonical = definitions.theTypeItself(type);
        if (canonical.isEmpty()) {
            return java.util.Optional.empty();
        }
        java.util.Optional<List<cloud.jengu.dbo.definitions.DefinitionStore.Finding>> found =
                definitions.findingsUnder(payload, canonical.get());
        if (found.isEmpty()) {
            return java.util.Optional.empty();
        }
        List<String> refusing = new ArrayList<>();
        for (var finding : found.get()) {
            if (finding.refuses()) {
                refusing.add(finding.says());
            }
        }
        return java.util.Optional.of(refusing);
    }

    /**
     * The sentences the database's own unknown-element check produced for this
     * document, so a type told to keep them subtracts these rather than
     * matching on their words.
     *
     * <p>The mirror of {@link ElementPayloads#unknownElementsIn}, for the path
     * where the database answered alone. Same rule, two answerers, and neither
     * of them is read by its prose.
     */
    private List<String> unknownSaidByTheDatabase(String type, byte[] payload) {
        if (definitions == null) {
            return List.of();
        }
        java.util.Optional<String> canonical = definitions.theTypeItself(type);
        if (canonical.isEmpty()) {
            return List.of();
        }
        java.util.Optional<List<cloud.jengu.dbo.definitions.DefinitionStore.Finding>> found =
                definitions.findingsUnder(payload, canonical.get());
        if (found.isEmpty()) {
            return List.of();
        }
        List<String> said = new ArrayList<>();
        for (var finding : found.get()) {
            if ("unknown".equals(finding.key()) && finding.refuses()) {
                said.add(finding.says());
            }
        }
        return said;
    }

    /**
     * The type a document declares, read from its bytes.
     *
     * <p>The same reader {@link #undefinedTypeOf} uses, which needs no context
     * — it is a JSON object with a {@code resourceType} in it, and asking the
     * element model was only ever convenient.
     */
    private String typeInBytes(byte[] payload) {
        try {
            return org.hl7.fhir.utilities.json.parser.JsonParser
                    .parseObject(new java.io.ByteArrayInputStream(payload))
                    .asString("resourceType");
        } catch (Exception notEvenJson) {
            return null;
        }
    }

    /** Whether this type's envelope is computed where the bytes are. */
    private boolean extractedByTheDatabase(String typeName) {
        return types.stream().filter(t -> t.typeName().equals(typeName)).findFirst()
                .map(t -> t.extraction() == FhirTypeConfig.Extraction.IN_THE_DATABASE)
                .orElse(false);
    }

    /**
     * A write finished without the document ever becoming an Element.
     *
     * <p>What is left after the parse goes: the findings the database gave,
     * whatever this type was told to keep, and the shape stamps — which the
     * toolchain answered by fetching a StructureDefinition out of the corpus
     * to read one string, and the expansion recorded beside every element.
     */
    private Accepted withoutParsing(String type, byte[] payload, List<String> found) {
        List<String> issues = new ArrayList<>(found);
        if (keepsWhatItCannotRead(type)) {
            List<String> unknown = unknownSaidByTheDatabase(type, payload);
            if (!unknown.isEmpty()) {
                issues.removeAll(unknown);
                if (keptUnknown.add(type)) {
                    LOG.info("a {} arrived carrying {} element(s) this face does not define, "
                            + "and this type is declared to keep them: they are stored, "
                            + "returned, and answerable by nothing", type, unknown.size());
                }
            }
        }
        if (!issues.isEmpty()) {
            if (!authoredElsewhere(type)) {
                throw new ValidationFailedException(type, issues);
            }
            LOG.warn("accepted with findings: type={} findings={} first={}",
                    type, issues.size(), issues.get(0));
        }
        return new Accepted(type, payload, stampsFromTheRows(payload));
    }

    /**
     * The shape stamps for what this document claims, from the rows.
     *
     * <p>A stamp is the claimed canonical and the version that canonical
     * declares. The version used to come from a StructureDefinition fetched
     * out of the worker context; the expansion wrote it into every element row
     * of that definition, so it is a lookup rather than a corpus.
     */
    private List<String> stampsFromTheRows(byte[] payload) {
        if (definitions == null) {
            return List.of();
        }
        List<String> stamps = new ArrayList<>();
        for (String claimed : claimedIn(payload)) {
            String version = definitions.versionOf(claimed);
            if (version != null && !version.isBlank()) {
                stamps.add(claimed + "|" + version);
            }
        }
        return stamps;
    }

    /**
     * Whether any type here would still consult the toolchain's view.
     *
     * <p>A type judged by the database and extracted in the database never
     * reaches it: the write is decided from the rows and the envelope is
     * computed where the bytes are. When every declared type says both, the
     * view is a quarter of a gigabyte nothing asks a question of.
     *
     * <p>Conservative on purpose — one type that has not said both is enough
     * to keep it, because that type's writes are judged by the toolchain and
     * a store that could not judge them would accept whatever arrived.
     */
    private boolean nothingHereReadsTheView() {
        return !types.isEmpty() && types.stream().allMatch(t ->
                t.verdict() == FhirTypeConfig.Verdict.THE_DATABASE
                        && t.extraction() == FhirTypeConfig.Extraction.IN_THE_DATABASE);
    }

    /** Whether this type was told to hold an element its definition does not declare. */
    private boolean keepsWhatItCannotRead(String type) {
        return types.stream().filter(t -> t.typeName().equals(type)).findFirst()
                .map(t -> t.unknown() == FhirTypeConfig.Unknown.KEPT)
                .orElse(false);
    }

    /** Types already said about, so the saying is once and not per document. */
    private final java.util.Set<String> keptUnknown =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The profiles a document claims, as written. */
    private static List<String> claimedIn(byte[] payload) {
        Object document = Json.parse(new String(payload, StandardCharsets.UTF_8));
        Object meta = document instanceof java.util.Map<?, ?> map ? map.get("meta") : null;
        return meta == null ? List.of() : Json.strings(meta, "profile");
    }

    /** What the database made of the writes it was shown, for whoever reports it. */
    public String advisoryTally() {
        return advisory.toString();
    }

    /**
     * The same tally, as numbers rather than as a line, for a deployment that
     * reports it. {@code notHeld} is the one to read first: it counts writes
     * this store could not compare at all, because the tenant holds no
     * expanded rows for what was written — which is every type nobody declared
     * a definition for, and says the database is not answering those writes
     * rather than agreeing about them.
     */
    @Override
    public java.util.Map<String, Long> answeredBesideTheToolchain() {
        AdvisoryVerdicts.Tally now = advisory.tally();
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        out.put("compared", now.compared());
        out.put("agreed", now.agreed());
        out.put("onlyTheToolchain", now.onlyTheToolchain());
        out.put("onlyTheDatabase", now.onlyTheDatabase());
        out.put("notHeld", now.notHeld());
        out.put("failed", now.failed());
        return out;
    }

    /**
     * Take apart every structure this tenant holds that is not taken apart
     * already (REQ-DBO-VER-A-DEFINITION-IS-EXPANDED-WHEN-IT-ARRIVES).
     *
     * <p>What moved, and only what moved: the inventory says which record
     * each held expansion came from, so a definition whose record is where it
     * was is passed over without its payload being read. A tenant that
     * changed nothing writes nothing, which is what lets this be called at
     * bring-up as well as at every arrival — the first bring-up after an
     * upgrade is where rows that never existed come into being, and a tenant
     * whose rows were dropped for a rebuild is the same case.
     *
     * <p>A profile that states only what it CHANGES is expanded from the
     * snapshot its face made for it, not from the record: a differential
     * names a handful of elements and inherits the rest, and rows for the
     * handful would be a checker enforcing the author's edits and nothing
     * else. The face snapshots a tenant's own profiles against the base they
     * derive from when it builds the view, which is where this reads them
     * from — asked for only when there is one, so a tenant whose definitions
     * all carry their own snapshot never builds a view to expand them.
     *
     * <p>One at a time per tenant, under the view's own lock. The write that
     * moved a profile and the round that saw it arrive both expand, and both
     * found the same definition not yet expanded and wrote its rows: the
     * second failed on the first's, and the write that had already been
     * stored answered 500. Taken in turn, the second finds the rows current
     * and writes nothing.
     *
     * @return how many definitions were expanded
     */
    public int expandDefinitionsHeld() {
        building.lock();
        try {
            return expandHeldInTurn();
        } finally {
            building.unlock();
        }
    }

    private int expandHeldInTurn() {
        if (definitions == null
                || types.stream().noneMatch(t -> "StructureDefinition".equals(t.typeName()))) {
            return 0;
        }
        java.util.Map<String, Long> expanded = definitions.expandedFrom();
        java.util.Map<String, Long> kept = definitions.keptSnapshots();
        List<cloud.jengu.dbo.definitions.DefinitionStore.Expanded> moved = new ArrayList<>();
        Map<String, cloud.jengu.dbo.core.api.Held> differential = new java.util.LinkedHashMap<>();
        // Profiles whose rows are already here and whose snapshot is not.
        //
        // The skip below is about the ROWS: a definition expanded at this
        // version has nothing to re-derive. A kept snapshot is a second
        // derivation from the same definition and it does not follow the
        // rows, because which route a tenant took decides which of the two it
        // arrives holding — one that read a chain expanded and kept, one that
        // loaded an image inherited rows and, before this, nothing else.
        // Left to the one skip, the kept set became a record of what THIS
        // process happened to generate rather than of what the definitions
        // imply, and two tenants holding one face disagreed about a table
        // derived from definitions they agree on.
        Map<String, cloud.jengu.dbo.core.api.Held> unkept = new java.util.LinkedHashMap<>();
        for (cloud.jengu.dbo.core.api.Held held
                : store.inventory("StructureDefinition", List.of())) {
            String canonical = canonicalOf(held);
            if (canonical == null) {
                continue;
            }
            boolean rowsAreCurrent =
                    Long.valueOf(held.versionId()).equals(expanded.get(canonical));
            if (rowsAreCurrent && Long.valueOf(held.versionId()).equals(kept.get(canonical))) {
                continue;
            }
            StoredObject stored = store.get("StructureDefinition", held.id()).orElse(null);
            if (stored == null) {
                continue;
            }
            DefinitionElements.Expansion expansion;
            try {
                expansion = DefinitionElements.of(stored.payload());
            } catch (IllegalArgumentException noSnapshot) {
                // It states only what it changes, so a snapshot has to be made
                // for it — to expand it, or only to keep it where the rows are
                // here already.
                (rowsAreCurrent ? unkept : differential).put(canonical, held);
                continue;
            }
            // It carries its own snapshot, so there is nothing to keep: what
            // would be kept is what the record already holds.
            if (rowsAreCurrent) {
                continue;
            }
            moved.add(new cloud.jengu.dbo.definitions.DefinitionStore.Expanded(
                    canonical, expansion.version(), expansion.type(), expansion.kind(),
                    expansion.base(), expansion.derivation(),
                    held.id(), held.versionId(), expansion.elements(), expansion.invariants()));
        }
        // A DEFINITION WITHOUT A SNAPSHOT IS THE ONE THING THIS FACE CANNOT
        // EXPAND. Everything below it reads the snapshot the definition
        // carries, which is what a published definition contains; a profile
        // stating only what it CHANGES has to be snapshotted against its base
        // first, and the only thing that can do that is the loaded
        // specification this face exists not to hold. Building one here to
        // expand a handful of profiles would put the whole specification back
        // in the heap and answer every later write from it — so they are named
        // and left unexpanded, and nothing claims to check them.
        int unresolved = 0;
        if (indexFace && !(differential.isEmpty() && unkept.isEmpty())) {
            LOG.warn("this face judges writes from the index and {} definition(s) state only "
                    + "what they change, so they cannot be expanded here and nothing checks "
                    + "against them: {}",
                    differential.size() + unkept.size(),
                    new java.util.TreeSet<>(differential.keySet()).stream().limit(8).toList());
        } else {
            unresolved = expandedFromTheView(differential, moved);
        }
        definitions.replaceAll(moved);
        if (!indexFace) {
            keepSnapshotsFor(unkept);
        }
        compileParametersHeld();
        if (!moved.isEmpty() || unresolved > 0) {
            LOG.info("definitions expanded: structures={} elements={} fromTheirDifferential={}"
                    + " withoutABase={}",
                    moved.size(),
                    moved.stream().mapToInt(one -> one.elements().size()).sum(),
                    differential.size() - unresolved, unresolved);
        }
        return moved.size();
    }

    /**
     * A snapshot kept for a profile whose rows are already here.
     *
     * <p>The same derivation the expansion does, for the profiles the
     * expansion skips. A definition expanded at this version has no rows to
     * re-derive, and until this ran it also had no snapshot kept unless the
     * process that expanded it happened to be this one — so a tenant that
     * loaded an image and a tenant that read the chain ended up disagreeing
     * about a table that is derived from definitions they agree on.
     *
     * <p>Costs a view only when something is missing, which is the same rule
     * the expansion follows. A tenant whose profiles all carry their own
     * snapshot, or all have one kept, asks for no view here.
     */
    private void keepSnapshotsFor(Map<String, cloud.jengu.dbo.core.api.Held> unkept) {
        if (unkept.isEmpty()) {
            return;
        }
        org.hl7.fhir.r5.context.SimpleWorkerContext view = elementPayloads().context();
        for (Map.Entry<String, cloud.jengu.dbo.core.api.Held> entry : unkept.entrySet()) {
            if (!viewIsOf(entry.getKey(), entry.getValue())) {
                // The profile moved since this view was built. What moved it
                // rebuilds the view and expands again, from the version it
                // wrote.
                continue;
            }
            byte[] snapshotted = snapshotFrom(view, entry.getKey());
            if (snapshotted == null) {
                // The rows are here, so this profile was resolvable when they
                // were made. That it is not now is worth saying rather than
                // passing over: what checks against it is the rows, and they
                // stay, but nothing will keep its snapshot either.
                LOG.warn("the profile {} has its rows and its face can no longer resolve it "
                        + "against its base, so no snapshot is kept for it", entry.getKey());
                continue;
            }
            definitions.rememberSnapshot(entry.getKey(), entry.getValue().id(),
                    entry.getValue().versionId(), snapshotted);
        }
    }

    /**
     * The profiles that state only what they change, expanded from the
     * snapshot the face made for them.
     *
     * <p>A profile the face could not snapshot is not here to be found: the
     * view refuses one it cannot resolve against its base rather than
     * offering it half-formed, so it is counted and named, and no row claims
     * to check it.
     *
     * @return how many could not be resolved
     */
    private int expandedFromTheView(
            Map<String, cloud.jengu.dbo.core.api.Held> differential,
            List<cloud.jengu.dbo.definitions.DefinitionStore.Expanded> moved) {
        if (differential.isEmpty()) {
            return 0;
        }
        org.hl7.fhir.r5.context.SimpleWorkerContext view = elementPayloads().context();
        int unresolved = 0;
        for (Map.Entry<String, cloud.jengu.dbo.core.api.Held> entry : differential.entrySet()) {
            if (!viewIsOf(entry.getKey(), entry.getValue())) {
                // As in keepSnapshotsFor: expanded from this view, the rows
                // would say what the profile used to and claim to be current.
                continue;
            }
            byte[] snapshotted = snapshotFrom(view, entry.getKey());
            if (snapshotted == null) {
                unresolved++;
                LOG.warn("the profile {} states only what it changes and its face could not "
                        + "resolve it against its base, so nothing checks against it",
                        entry.getKey());
                continue;
            }
            // Kept, because it has just been made and nothing kept it before.
            // The rows below are derived from these bytes and are stored; the
            // bytes were thrown away, so the next process to serve this
            // profile generated them again. They are derived data beside
            // derived data now, which means a face image carries them and a
            // tenant brought up from one finds the snapshot already made.
            definitions.rememberSnapshot(entry.getKey(), entry.getValue().id(),
                    entry.getValue().versionId(), snapshotted);
            DefinitionElements.Expansion expansion = DefinitionElements.of(snapshotted);
            moved.add(new cloud.jengu.dbo.definitions.DefinitionStore.Expanded(
                    entry.getKey(), expansion.version(), expansion.type(), expansion.kind(),
                    expansion.base(), expansion.derivation(),
                    entry.getValue().id(), entry.getValue().versionId(),
                    expansion.elements(), expansion.invariants()));
        }
        return unresolved;
    }

    /**
     * One profile as the face holds it, snapshot and all.
     *
     * <p>The toolchain keeps every version's definitions in one internal
     * model, so what comes back is that model's spelling of this profile
     * rather than the face's. The elements are the same elements — the same
     * ids, paths, counts and bindings, which is all an expansion reads — and
     * the alternative is a snapshot generator of our own, which is the one
     * thing the design says to port last.
     */
    private static byte[] snapshotFrom(org.hl7.fhir.r5.context.SimpleWorkerContext view,
            String canonical) {
        org.hl7.fhir.r5.model.StructureDefinition held = view.fetchResource(
                org.hl7.fhir.r5.model.StructureDefinition.class, canonical);
        if (held == null || !held.hasSnapshot()) {
            return null;
        }
        try {
            return new org.hl7.fhir.r5.formats.JsonParser().composeBytes(held);
        } catch (java.io.IOException unwritable) {
            LOG.warn("the profile {} could not be written back out to be expanded: {}",
                    canonical, unwritable.getMessage());
            return null;
        }
    }

    private static String canonicalOf(cloud.jengu.dbo.core.api.Held held) {
        return held.identifiers().stream()
                .filter(i -> cloud.jengu.dbo.core.api.Identifier.CANONICAL_SYSTEM.equals(i.system()))
                .map(cloud.jengu.dbo.core.api.Identifier::value)
                .findFirst().orElse(null);
    }

    /**
     * The tenant's own StructureDefinitions, read once at construction.
     *
     * <p>Read HERE rather than by the face: a face capability is a pure
     * transformation and never reaches the store, so what a tenant defined
     * arrives as data the facade fetched. The facade may — it is the thing
     * that acts.
     *
     * <p>A tenant with no StructureDefinition type declared has none, which
     * is an ordinary answer: it validates against the carried pack alone,
     * exactly as before.
     */
    @Override
    public java.util.Optional<cloud.jengu.dbo.core.face.ShapeConversion> shapeConversion() {
        Object view = payloads();
        if (!(view instanceof ElementPayloads)) {
            return java.util.Optional.empty();
        }
        // A view of its own, built here and dropped with the conversion.
        //
        // The maps used to ride in the serving view, which meant every
        // process that served this tenant held its converters whether or not
        // anything ever ran one — and a reshape is an operator asking for
        // something, once, not a thing a request does. So the cost is paid
        // where the asking is: the face base is shared by construction, so
        // what this builds on top of it is the copy and the maps.
        List<String> maps = storedMaps(store);
        if (maps.isEmpty()) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(new ElementShapeConversion(
                version.payloadsFor(terms, profilesForTheView(), maps)));
    }

    /** The tenant's own converters, alongside its own profiles. */
    private static List<String> storedMaps(ObjectStore engine) {
        try {
            return everyHeld(engine, "StructureMap");
        } catch (RuntimeException e) {
            // A tenant that does not register StructureMap has no converters,
            // which is a shape of tenant, not a broken one.
            return List.of();
        }
    }

    /**
     * Every document of the type, page after page until the store says it is
     * drained. This read used to take the first five hundred and stop, and a
     * tenant holding its whole version as records holds four times that: the
     * profile a document claimed was in the store and not in the view, and
     * the claim was refused as a profile the tenant did not have.
     */
    private static List<String> everyHeld(ObjectStore engine, String typeName) {
        List<String> out = new ArrayList<>();
        String cursor = null;
        cloud.jengu.dbo.core.api.feed.FeedChunk<StoredObject> chunk;
        do {
            chunk = engine.page(cloud.jengu.dbo.core.api.Criteria.of(typeName).limit(500), cursor);
            for (StoredObject stored : chunk.items()) {
                out.add(new String(stored.payload(), StandardCharsets.UTF_8));
            }
            cursor = chunk.nextCursor();
        } while (!chunk.drained() && cursor != null);
        return out;
    }

    /**
     * A document claiming a profile this tenant holds but has not loaded gets
     * the profile loaded, once, before it is judged.
     *
     * <p>The validation view is built from what the store held when it was
     * built, and a shape can arrive afterwards by a path the facade never
     * served — replicated from a zone, restored from an archive, applied by a
     * lane. The runtime watches for that and rebuilds, which is the right
     * place for it and is not the only place it can be needed: a watch reads a
     * feed, and whether every arrival reaches that feed is a property of every
     * writer rather than of this store. So the claim itself is also an
     * occasion — the one moment where being wrong about it is visible to
     * somebody, as a refusal naming a profile they can see in the store.
     *
     * <p>It costs one indexed lookup, and only for a claim the view cannot
     * already answer: a claim on a shape nobody here has is a lookup and the
     * refusal it always got.
     */
    private void loadClaimedShapesThisTenantHolds(Object document) {
        if (terms == null
                || !(document instanceof org.hl7.fhir.r5.elementmodel.Element element)) {
            return;
        }
        for (org.hl7.fhir.r5.elementmodel.Element meta : element.getChildrenByName("meta")) {
            for (org.hl7.fhir.r5.elementmodel.Element claimed
                    : meta.getChildrenByName("profile")) {
                String url = claimed.primitiveValue();
                if (url == null || url.isBlank() || shapesInView.contains(url)) {
                    continue;
                }
                boolean held = !store.getByIdentifier("StructureDefinition",
                        List.of(new cloud.jengu.dbo.core.api.Identifier(
                                cloud.jengu.dbo.core.api.Identifier.CANONICAL_SYSTEM, url)))
                        .isEmpty();
                if (held) {
                    // One rebuild answers every claim in this document, and a
                    // second claim on the same pass would find it loaded.
                    rebuiltIfShapesMoved("StructureDefinition");
                    return;
                }
            }
        }
    }

    /**
     * The canonical url of each stored profile, read from the payload the way
     * the rest of this store reads a declared field — enough to know which
     * shapes the view was built from, without parsing them a second time.
     */
    private static java.util.Set<String> canonicalsOf(List<String> profiles) {
        java.util.Set<String> urls = new java.util.HashSet<>();
        for (String profile : profiles) {
            int at = profile.indexOf("\"url\"");
            if (at < 0) {
                continue;
            }
            int from = profile.indexOf('"', profile.indexOf(':', at)) + 1;
            int to = from <= 0 ? -1 : profile.indexOf('"', from);
            if (from > 0 && to > from) {
                urls.add(profile.substring(from, to));
            }
        }
        return java.util.Set.copyOf(urls);
    }

    private static List<String> storedProfiles(ObjectStore engine) {
        try {
            return everyHeld(engine, "StructureDefinition");
        } catch (RuntimeException e) {
            // A tenant that does not register StructureDefinition is not a
            // tenant whose bring-up should fail over profiles it never had.
            return List.of();
        }
    }

    /**
     * The same profiles, with a kept snapshot standing in for the differential
     * it was made from.
     *
     * <p>What the view does with a profile that has no snapshot is generate
     * one, every time a process builds a view. Handing it the snapshotted form
     * instead leaves it nothing to build — not by changing what it does, but
     * by giving it a definition that is already complete, which is the case it
     * already handles by doing nothing.
     *
     * <p>Walked as an inventory rather than as payloads, because the canonical
     * is what a kept snapshot is keyed by and the inventory is where the store
     * already holds it. Reading it back out of the bytes would be a second
     * answer to a question the record answers, and would find the wrong
     * {@code "url"} on the day one appears inside a fixed value.
     */
    private List<String> profilesForTheView() {
        List<cloud.jengu.dbo.core.api.Held> inventory;
        try {
            inventory = FaceBase.inventoryOf(store, "StructureDefinition");
        } catch (RuntimeException notHeldHere) {
            // A tenant that does not register StructureDefinition is not a
            // tenant whose bring-up should fail over profiles it never had.
            return List.of();
        }
        List<String> forTheView = new ArrayList<>(inventory.size());
        for (cloud.jengu.dbo.core.api.Held held : inventory) {
            String canonical = FaceBase.canonicalOf(held);
            // At the version this tenant holds, never merely under this
            // canonical. A profile that has moved on was snapshotted from
            // what it used to say, and a view given that validates against a
            // definition the tenant no longer holds — which is how a write
            // its own stamp should have refused came back accepted.
            // A store can be built without a definition store at all — the
            // constructor above leaves it null — and then there are no kept
            // snapshots to ask about, only what the store holds. Guarded
            // here for the same reason expandDefinitionsHeld guards: a
            // caller with no tenant database is a shape of caller.
            byte[] kept = canonical == null || definitions == null
                    ? null : definitions.snapshotOf(canonical, held.versionId());
            if (kept != null) {
                forTheView.add(new String(kept, StandardCharsets.UTF_8));
                continue;
            }
            // By id, not by canonical, so a profile holding no canonical at
            // all still reaches the view. It cannot have a kept snapshot —
            // nothing could key one — and it is exactly the profile that was
            // silently dropped when this read by canonical and found nothing.
            store.get("StructureDefinition", held.id())
                    .map(stored -> new String(stored.payload(), StandardCharsets.UTF_8))
                    .ifPresent(forTheView::add);
        }
        return forTheView;
    }

    /** The engine, for the one caller that writes several entries as one unit. */
    cloud.jengu.dbo.core.api.ObjectStore engine() {
        return store;
    }

    @Override
    public String bundle(String bundleJson) {
        Object document = payloads().read(null, bundleJson.getBytes(StandardCharsets.UTF_8));
        return new ElementBundles(this, elementPayloads().context())
                .process((org.hl7.fhir.r5.elementmodel.Element) document);
    }

    @Override
    public String historyBundle(String typeName, String id) {
        List<StoredObject> history = store.history(typeName, id);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        write("history", new PayloadFraming.Facts((long) history.size(),
                baseUrl + "/" + typeName + "/" + id + "/_history", null),
                history, null, null, out);
        return out.toString(StandardCharsets.UTF_8);
    }

    // ----------------------------------------------------------- searching

    /**
     * Starts this tenant's subscription dispatching.
     *
     * <p>Here because this is the face that serves: the personalities carry
     * their own halves of this, hung off stores no request reaches. What
     * crosses back is something to close, so the composition root starts it
     * and stops it and knows nothing else about it.
     */
    @Override
    public java.util.Optional<AutoCloseable> dispatchNotifications(
            cloud.jengu.dbo.core.api.feed.ChangeFeed feed,
            javax.sql.DataSource dataSource, long pollMillis) {
        return dispatchNotifications(feed, dataSource, pollMillis, null);
    }

    @Override
    public java.util.Optional<AutoCloseable> dispatchNotifications(
            cloud.jengu.dbo.core.api.feed.ChangeFeed feed,
            javax.sql.DataSource dataSource, long pollMillis,
            cloud.jengu.dbo.core.api.feed.Watching watching) {
        cloud.jengu.dbo.subscriptions.SubscriptionEngine engine =
                new cloud.jengu.dbo.subscriptions.SubscriptionEngine(dataSource, version.code(), store,
                        feed, ElementSubscriptions.source(store, inForce()),
                        ElementSubscriptions.criteriaCompiler(inForce()),
                        new cloud.jengu.dbo.subscriptions.RestHookTransport())
                        // Both halves, because a tenant may hold either: a
                        // criteria subscription is the R4 spelling and a topic
                        // one the R5, and each source answers nothing for the
                        // other's shape rather than guessing.
                        .withTopics(ElementSubscriptions.topicSource(store, inForce()),
                                ElementSubscriptions.composer(),
                                ElementSubscriptions.filterCompiler(inForce()));
        if (watching != null) {
            engine.watching(watching);
        }
        engine.start(pollMillis);
        return java.util.Optional.of(engine);
    }

    @Override
    public Criteria narrow(String typeName, Map<String, String> params) {
        // ElementSearch.compile and nothing else: this is the face that
        // actually serves the searches, so the expression cannot differ from
        // the one a caller measured the stock with.
        return ElementSearch.compile(inForce(), typeName, params).criteria();
    }

    @Override
    public String search(String typeName, Map<String, String> params, String cursor) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            search(typeName, params, cursor, out);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write a page into memory", e);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /**
     * A page is written as it is produced: the frame first, then each
     * member as the cursor reaches it. Memory is one member rather than one
     * page, and a reader sees the first byte before the last row is read.
     */
    @Override
    public void search(String typeName, Map<String, String> params, String cursor,
            OutputStream out) throws IOException {
        ElementSearch.Compiled compiled = ElementSearch.compile(inForce(), typeName, params);

        if (compiled.byId() != null) {
            List<StoredObject> hit = store.get(typeName, compiled.byId())
                    .map(List::of).orElse(List.of());
            write("searchset", new PayloadFraming.Facts((long) hit.size(), selfUrl(typeName, params),
                    null), hit, null, compiled.elements(), out);
            return;
        }
        if (compiled.countOnly()) {
            out.write(("{\"resourceType\":\"Bundle\",\"type\":\"searchset\",\"total\":"
                    + store.count(compiled.criteria()) + "}").getBytes(StandardCharsets.UTF_8));
            return;
        }

        FeedChunk<StoredObject> chunk = store.page(compiled.criteria(), cursor);
        List<StoredObject> included = included(compiled, chunk);
        write("searchset", new PayloadFraming.Facts(null, selfUrl(typeName, params),
                nextUrl(typeName, params, chunk)), chunk.items(), included, compiled.elements(),
                out);
    }

    /**
     * The objects an {@code _include} asks for, gathered before the page is
     * written.
     *
     * <p>They cannot stream: an included object is found by following a
     * reference out of a member, so the members have to have been read. It is
     * bounded by the page, and only when the caller asked for it.
     */
    private List<StoredObject> included(ElementSearch.Compiled compiled,
            FeedChunk<StoredObject> chunk) {
        if (compiled.includeRefParams().isEmpty()) {
            return null;
        }
        // From the edges the write extracted, not from the documents again.
        //
        // Every payload's references are pulled out on write and keyed by the
        // search parameter that found them — which is the same name a caller
        // spells in an _include. So the targets of a page are an indexed read
        // per member, where this used to parse every member through the
        // element model and evaluate a FHIRPath expression over it per
        // parameter. Same answer, and it was the last thing on the serving
        // path that wanted the version's definitions in memory.
        Set<String> wanted = new HashSet<>();
        for (String refParam : compiled.includeRefParams()) {
            wanted.add(ElementEnvelopes.pathName(refParam));
        }
        List<StoredObject> included = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (StoredObject item : chunk.items()) {
            for (cloud.jengu.dbo.core.api.Envelope.ReferenceEdge edge
                    : store.edgesOf(item.typeName(), item.id())) {
                if (!wanted.contains(edge.refType())) {
                    continue;
                }
                if (seen.add(edge.targetType() + "/" + edge.targetId())) {
                    store.get(edge.targetType(), edge.targetId()).ifPresent(included::add);
                }
            }
        }
        return included;
    }

    private void write(String frameType, PayloadFraming.Facts facts, List<StoredObject> members,
            List<StoredObject> included, List<String> elements, OutputStream out) {
        try {
            // BEFORE a byte is written: a document is streamed, so a refusal
            // discovered mid-stream cannot become a status code — it would
            // arrive as a 200 with a truncated body, which is precisely the
            // half-answer this refusal exists to prevent (found by the test).
            for (StoredObject member : members) {
                refuseIfTooNew(member);
            }
            if (included != null) {
                for (StoredObject member : included) {
                    refuseIfTooNew(member);
                }
            }
            PayloadFraming.Frame frame = framing.frame(frameType, facts);
            out.write(frame.prologue());
            boolean first = true;
            for (StoredObject member : members) {
                if (!first) {
                    out.write(frame.separator());
                }
                first = false;
                framing.member(member(member, PayloadFraming.Member.MATCHED, elements), out);
            }
            if (included != null) {
                for (StoredObject member : included) {
                    if (!first) {
                        out.write(frame.separator());
                    }
                    first = false;
                    framing.member(member(member, PayloadFraming.Member.INCLUDED, elements), out);
                }
            }
            out.write(frame.epilogue());
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write a document to the reader", e);
        }
    }

    private PayloadFraming.Member member(StoredObject stored, String role,
            List<String> elements) {
        // A search whose answer would contain a too-new object is refused
        // WHOLE, naming it. Quietly omitting it is the failure this store
        // refuses everywhere: a short answer looks like an answer.
        refuseIfTooNew(stored);
        ElementAncestors.Stamps stamps = stampsFor(stored);
        return new PayloadFraming.Member(stored.typeName(), stored.id(), stored.versionId(),
                stored.payload(), baseUrl + "/" + stored.typeName() + "/" + stored.id(), role,
                elements, stamps.source(), stamps.handling(), stamps.tag(), stamps.shape());
    }

    private String selfUrl(String typeName, Map<String, String> params) {
        return baseUrl + "/" + typeName + query(params);
    }

    private String nextUrl(String typeName, Map<String, String> params,
            FeedChunk<StoredObject> chunk) {
        if (chunk.drained() || chunk.nextCursor() == null) {
            // Drained matters as much as the cursor: a page that emptied the
            // selection still has a position after its last row, and offering
            // it sends a reader round again for nothing.
            return null;
        }
        String query = query(params);
        return baseUrl + "/" + typeName + (query.isEmpty() ? "?" : query + "&")
                + "_cursor=" + chunk.nextCursor();
    }

    private static String query(Map<String, String> params) {
        if (params.isEmpty()) {
            return "";
        }
        StringBuilder query = new StringBuilder("?");
        params.forEach((name, value) -> {
            if (query.length() > 1) {
                query.append('&');
            }
            query.append(name).append('=').append(value);
        });
        return query.toString();
    }

    // ------------------------------------------------------------- telling

    /**
     * What this store answers: {@code $validate}, on every type it
     * serves, on every version this face serves.
     *
     * <p>It lives here rather than in each personality because the face is one
     * implementation for all three versions — and because a store that declared
     * no operations was how {@code $validate} came to be announced by two
     * personalities and reachable through neither: the runtime builds this
     * store, and this store returned an empty list.
     */
    @Override
    public List<FhirOperation> operations() {
        return List.of(new FhirOperation() {
            @Override
            public String name() {
                return "validate";
            }

            @Override
            public String definition() {
                return "http://hl7.org/fhir/OperationDefinition/Resource-validate";
            }

            @Override
            public java.util.Set<String> types() {
                return types.stream().map(FhirTypeConfig::typeName)
                        .collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
            }

            @Override
            public Answer answer(String typeName, Map<String, String> query, String body) {
                String mode = query.getOrDefault("mode", "create");
                if (!"create".equals(mode) && !"update".equals(mode)) {
                    return Answer.status(400, operationOutcome("invalid",
                            "unsupported $validate mode: " + mode));
                }
                // 200 whatever the verdict: a caller who asked correctly did
                // not make a bad request, and the outcome carries the answer.
                return Answer.ok(validationOutcome(body, query.get("profile")));
            }
        });
    }

    @Override
    public String validationOutcome(String resourceJson) {
        Object document = payloads().read(null, resourceJson.getBytes(StandardCharsets.UTF_8));
        // Everything the face has to say, not only what would refuse the write
        //: a caller asking whether this is acceptable is also asking what
        // is questionable about it.
        return ElementOutcomes.issues(payloads().check(payloads().typeOf(document), document, null),
                null);
    }

    /**
     * Against a named shape: a canonical this face carries, or a declared
     * step's input shape.
     *
     * <p>A step id is accepted where a profile is expected because that is the
     * question a caller actually has — <em>would this be accepted as the input
     * to this step</em> — and making them look the canonical up first would be
     * asking them to know something the catalogue already knows.
     *
     * <p><b>The refusal names the profile.</b> Told only "invalid" against an
     * unnamed shape, a caller cannot tell whether they used the wrong shape or
     * the wrong data, and those have different fixes.
     */
    @Override
    public String validationOutcome(String resourceJson, String profile) {
        if (profile == null || profile.isBlank()) {
            return validationOutcome(resourceJson);
        }
        String shape = profile;
        if (profile.matches("[a-z][a-z0-9-]*\\.[a-z][a-z0-9-]*\\.[a-z][a-z0-9-]*")) {
            java.util.Optional<cloud.jengu.dbo.core.process.StepDeclaration> step =
                    steps.byId(profile);
            if (step.isEmpty()) {
                return ElementOutcomes.outcome("not-found",
                        "no step '" + profile + "' is declared here, so there is no shape to "
                                + "validate against");
            }
            if (step.get().consumes().isEmpty()) {
                return ElementOutcomes.outcome("not-supported",
                        "step '" + profile + "' declares no input shape, so there is nothing "
                                + "for a resource to conform to");
            }
            shape = step.get().consumes().get();
        }
        Object document = payloads().read(null, resourceJson.getBytes(StandardCharsets.UTF_8));
        return ElementOutcomes.issues(payloads().check(payloads().typeOf(document), document, shape),
                shape);
    }

    @Override
    public String operationOutcome(String issueCode, String diagnostics) {
        return ElementOutcomes.outcome(issueCode, diagnostics);
    }

    @Override
    public String operationOutcome(String issueCode,
            List<cloud.jengu.dbo.fhir.common.Finding> findings) {
        return ElementOutcomes.outcome(issueCode, findings);
    }

    @Override
    public String internalFault(String diagnostics) {
        return ElementOutcomes.fault(diagnostics);
    }

    @Override
    public String capabilityStatement(String base) {
        return capabilityStatement(base, List.of());
    }

    @Override
    public String capabilityStatement(String base, Collection<FhirOperation> served) {
        return capabilityStatement(base, served, java.util.Map.of());
    }

    @Override
    public String capabilityStatement(String base, Collection<FhirOperation> served,
            java.util.Map<String, java.util.Set<String>> narrowedSearch) {
        return ElementCapability.statement(version, inForce(), types, base, served, narrowedSearch);
    }

    @Override
    public boolean knowsType(String typeName) {
        return types.stream().anyMatch(t -> t.typeName().equals(typeName));
    }

    /**
     * Answered from what this tenant declares, which is the one thing a
     * refusal can be certain of without reading anything.
     *
     * <p>It deliberately does not say whether the name is a resource type
     * elsewhere. The cheap sources cannot tell a resource from a datatype —
     * the rows hold the definitions this tenant was given rather than the
     * version's catalogue, and the package index names both — so the store
     * would be saying "declare it" about things that cannot be declared. The
     * one source that could answer is the loaded context, and a refusal that
     * builds the whole specification to explain itself costs more than the
     * request it refuses.
     *
     * <p>Saying what IS served answers the question underneath anyway: a
     * reader told this store holds these and not that can see at once whether
     * they mistyped or never declared it, and neither answer is guessed.
     */
    @Override
    public String noSuchType(String typeName, String path) {
        return operationOutcome("not-supported", "unknown resource type or endpoint: " + path
                + " — this tenant serves " + types.size() + " resource types and "
                + typeName + " is not one of them. A tenant serves the types its declaration "
                + "names; /metadata names every one of them.");
    }
}
