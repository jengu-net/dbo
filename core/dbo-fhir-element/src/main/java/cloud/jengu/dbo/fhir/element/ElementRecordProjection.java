package cloud.jengu.dbo.fhir.element;

import cloud.jengu.dbo.core.face.RecordProjection;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The engine's own records in FHIR's words: a run as a {@code Task}, an audit
 * entry as an {@code AuditEvent}.
 *
 * <p>One implementation for every version this face serves. R4, R5 and R6 do
 * not spell {@code AuditEvent} identically, and where they differ the
 * difference is a line here rather than a second implementation — three copies
 * of a projection drift the moment one of them is fixed.
 *
 * <p><b>Generated, never round-tripped.</b> A document built here carries no
 * stored payload, so the rule that forbids re-rendering stored bytes through a
 * model does not bite: nothing a caller sent is being rewritten. What it does
 * carry is the run's own account of itself, which is the engine's.
 */
final class ElementRecordProjection implements RecordProjection {

    /** The run vocabulary, in one place, because a system URL typed twice is two systems. */
    private static final String RUN = "urn:dbo:run";
    /**
     * The codes a run's output carries.
     *
     * <p>Its own URI, and not {@code urn:dbo:run}, which is the identifier
     * system of a run's KEY. One URI meaning both a namespace and a code
     * system left a client meeting it unable to tell which it had met, and
     * publishing both a NamingSystem and a CodeSystem there described the
     * ambiguity rather than resolving it. Named like its siblings —
     * {@code :run:performer}, {@code :run:tally} — which were never ambiguous
     * because they were never the run's own identifier.
     */
    /**
     * The shape a run takes when this face renders it. A client meets a
     * Task carrying seven dbo-owned systems; this is where it looks them up as
     * one thing rather than seven, and it is published before runs are served
     * over HTTP on purpose — after that, changing it is changing a live API.
     */
    static final String RUN_TASK_PROFILE = "https://dbo.dev/fhir/StructureDefinition/run-as-task";

    /**
     * Until when the application that asked for a run may collect what it was
     * given and what it produced: a time beside the task's status rather than
     * a status of its own, because the work is over either way.
     */
    static final String COLLECTABLE_UNTIL =
            "https://dbo.dev/fhir/StructureDefinition/collectable-until";

    /** The place a run was performed at, for one a place handed home. */
    static final String PERFORMED_AT =
            "https://dbo.dev/fhir/StructureDefinition/performed-at";

    private static final String RUN_OUTPUT = "urn:dbo:run:output";
    private static final String RUN_INPUT = "urn:dbo:run:input";
    private static final String MILESTONE = "urn:dbo:run:milestone";
    /** Who may take a task: automation as well as a person, or a person alone. */
    private static final String PERFORMER = "urn:dbo:run:performer";
    private static final String PROCESS = "urn:dbo:process";
    private static final String STEP = "urn:dbo:step";
    private static final String TALLY = "urn:dbo:run:tally";
    private static final String CORRELATION = "urn:dbo:correlation";
    private static final String EXECUTOR = "urn:dbo:executor";
    private static final String AUDIT_CODE_SYSTEM = "urn:dbo:audit";
    private static final String AUTH_CLIENT_ID = "urn:dbo:auth:client-id";
    /** A tenant by its code, as the deployment's declarations identify one. */
    private static final String TENANT = "urn:dbo:tenant";

    private final String domain;
    private final boolean auditIsCategorised;
    private final boolean focusIsABackbone;
    /**
     * R4 says who may perform a task as {@code performerType}, when it may
     * start as {@code restriction.period} and why it stands so as one
     * concept; R5 recast them as {@code requestedPerformer},
     * {@code requestedPeriod} and a {@code CodeableReference}, and R6 kept
     * R5's.
     */
    private final boolean requestedIsR4;

    /**
     * @param domain the storage domain this face claims — a run over any other
     *               renders nowhere here
     * @param code   the version code, which decides the shapes that differ
     */
    ElementRecordProjection(String domain, String code) {
        this.domain = domain;
        // R4 says type/subtype and a string outcome; R5 recast it as
        // category/code with a coded one, and R6 kept R5's shape.
        this.auditIsCategorised = !"r4".equals(code);
        // R6 recast Task.focus as a repeating backbone with a required
        // value[x]; before it, focus was one Reference.
        this.focusIsABackbone = "r6".equals(code);
        this.requestedIsR4 = "r4".equals(code);
    }

    @Override
    public Set<String> projects() {
        return Set.of("Run", "AuditEntry");
    }

    /**
     * What dbo says that FHIR has no word for, defined where a client can
     * fetch it.
     *
     * <p>Two resources for two kinds of thing, because conflating them would
     * be the same imprecision this is fixing: a set of codes is a
     * {@code CodeSystem}, and a namespace whose values are identifiers — a
     * run's key, an executor's name — is a {@code NamingSystem}. Where the
     * codes are dbo's own and closed, they are listed; where a module or an
     * application supplies them, the definition says {@code not-present}
     * rather than pretending to an enumeration it does not have.
     */
    @Override
    public List<String> vocabularies() {
        return List.of(
                codeSystem(AUDIT_CODE_SYSTEM, "DboAuditEventCodes",
                        "What an audited interaction was. dbo records its own "
                                + "(create, update, delete, read) and applications contribute "
                                + "business-level codes of their own.",
                        null),
                codeSystem(PERFORMER, "DboRunPerformer",
                        "Who may take a task: automation, and a person, who may take any "
                                + "open task.",
                        List.of("automation", "person")),
                codeSystem(PROCESS, "DboProcess",
                        "The process a run belongs to, named by the module that declares it.",
                        null),
                codeSystem(STEP, "DboStep",
                        "The step a run is at, named by the module that declares it.", null),
                codeSystem(TALLY, "DboRunTally",
                        "What a step counted — the names are the step's own.", null),
                codeSystem(RUN_OUTPUT, "DboRunOutput",
                        "What a run carries beside its tally: the outcome somebody must "
                                + "act on, each version it produced, how many it produced "
                                + "when it stopped naming them, and the milestone it reached.",
                        List.of("outcome", "produced", "produced-count", "milestone")),
                codeSystem(RUN_INPUT, "DboRunInput",
                        "The step's declared input slots, filled by the run — the codes "
                                + "are the step's own slot names.", null),
                codeSystem(MILESTONE, "DboRunMilestone",
                        "The milestone a long run last reported — the codes are the "
                                + "step's own declared points, and the position beside "
                                + "them is derived by the store, never asserted.", null),
                // Meta.security stamps carry this system on every served
                // resource, and a system on the wire must resolve
                //. The seven codes are exactly the seven handling
                // classes a tenant spec may declare -- the classification the
                // reader is being governed by, said where FHIR says it.
                codeSystem("urn:dbo:sync", "DboSync",
                        "Operational facts about a record's relation to a sync stream. "
                                + "'shadows' says this record locally overrides an upstream "
                                + "publication that is parked behind it.",
                        List.of("shadows")),
                codeSystem("urn:dbo:handling", "DboHandling",
                        "The handling class this store enforces on a record: who may "
                                + "write it, whether it may change, whether it is kept, and "
                                + "whether it may leave.",
                        List.of("operational", "projected-config", "replicated", "mirrored",
                                "store-authored", "audit", "ephemeral")),
                // The IDENTIFIER namespaces, answered the way FHIR answers
                // "what is this identifier system" — with a NamingSystem, not
                // with a CodeSystem it is not. A client that meets
                // urn:dbo:run as an identifier's system finds this by asking
                // the tenant it came from: NamingSystem?value=urn:dbo:run,
                // which is a search parameter every version defines.
                namingSystem(RUN, "DboRunKey",
                        "A run's own key, minted by the store that runs it."),
                namingSystem(CORRELATION, "DboCorrelation",
                        "What ties one caller's related work together across runs."),
                namingSystem(EXECUTOR, "DboExecutor",
                        "Which executor claimed and ran a step."),
                namingSystem(AUTH_CLIENT_ID, "DboAuthClientId",
                        "The client an access token was issued to, as the store knows it."),
                // The one extension this face puts on a served resource. A dbo
                // concept that rides in a resource is described by a definition
                // a client can fetch, or it is a convention somebody has to be
                // told about.
                originalContentExtension(),
                // The written-under stamp: meta carries which pack
                // profile versions a record was validated under, and a dbo
                // concept on the wire is described by a definition a client
                // can fetch.
                shapeStampExtension(),
                collectableUntilExtension(),
                runTaskProfile());
    }

    /**
     * An identifier namespace, said in FHIR's own words.
     *
     * <p>No {@code url}: the element does not exist in R4, and one document
     * that every served version accepts is worth more than three that differ
     * by a field nobody reads. Identity comes from the {@code uniqueId} of
     * type {@code uri} instead, which is the namespace itself and is the same
     * value in every version.
     *
     * <p>The date is fixed rather than the current one. It is required, and a
     * definition whose content changed on every boot would republish forever
     * and defeat the check that asks whether anything moved.
     */
    private static String namingSystem(String namespace, String name, String description) {
        return "{\"resourceType\":\"NamingSystem\",\"name\":" + Json.quoted(name)
                + ",\"status\":\"active\",\"kind\":\"identifier\""
                + ",\"date\":\"2026-01-01\",\"description\":" + Json.quoted(description)
                + ",\"uniqueId\":[{\"type\":\"uri\",\"value\":" + Json.quoted(namespace)
                + ",\"preferred\":true}]}";
    }

    /**
     * The definition of the extension a stored CodeSystem shell carries.
     *
     * <p>A shell says {@code content: not-present} because its concepts live
     * in the native form, and this extension remembers what the publisher
     * actually declared so the resource can be handed back as it arrived. A
     * client meets it on every read of a CodeSystem, and until now had nowhere
     * to look it up.
     *
     * <p>Differential only, as an extension definition normally is: the face
     * generates the snapshot when it caches the profile, the same as for
     * a tenant's own.
     */
    /**
     * A run as a {@code Task}, described where a client can fetch it.
     *
     * <p>The face already renders a run as a Task a FHIR client understands.
     * What it could not do was <em>say</em> so: the seven dbo-owned systems on
     * that Task were discoverable one at a time, as CodeSystems and
     * NamingSystems, and nothing tied them to the resource they ride on or
     * said which element carries which. A reader had to infer the shape from
     * an example, which is a convention somebody has to be told about.
     *
     * <p>Constraints only where the projection genuinely constrains, because
     * a profile that claims more than the renderer does is a second thing to
     * keep true. {@code intent} is fixed because every rendered run is an
     * order; {@code status} is not, because it is the run's own and the whole
     * point is that it varies.
     */
    static String runTaskProfile() {
        return "{\"resourceType\":\"StructureDefinition\",\"url\":"
                + Json.quoted(RUN_TASK_PROFILE)
                + ",\"name\":\"DboRunAsTask\",\"status\":\"active\""
                + ",\"kind\":\"resource\",\"abstract\":false,\"type\":\"Task\""
                + ",\"description\":\"How this store renders one of its own runs as a Task: "
                + "the run's key and correlation as identifiers, where it stands as status, "
                + "the milestone it reached as businessStatus, the process and step as code, "
                + "who holds it as owner — a person's role or an executor — who may take it "
                + "as the requested performer, and the step's declared slots as input.\""
                + ",\"baseDefinition\":\"http://hl7.org/fhir/StructureDefinition/Task\""
                + ",\"derivation\":\"constraint\""
                + ",\"differential\":{\"element\":["
                // The run's own key always; the correlation when the caller set one.
                + "{\"id\":\"Task.identifier\",\"path\":\"Task.identifier\",\"min\":1,"
                + "\"slicing\":{\"discriminator\":[{\"type\":\"value\","
                + "\"path\":\"system\"}],\"rules\":\"open\"}},"
                + "{\"id\":\"Task.identifier:key\",\"path\":\"Task.identifier\","
                + "\"sliceName\":\"key\",\"min\":1,\"max\":\"1\"},"
                + "{\"id\":\"Task.identifier:key.system\","
                + "\"path\":\"Task.identifier.system\",\"min\":1,\"fixedUri\":"
                + Json.quoted(RUN) + "},"
                + "{\"id\":\"Task.identifier:correlation\",\"path\":\"Task.identifier\","
                + "\"sliceName\":\"correlation\",\"min\":0,\"max\":\"1\"},"
                + "{\"id\":\"Task.identifier:correlation.system\","
                + "\"path\":\"Task.identifier.system\",\"min\":1,\"fixedUri\":"
                + Json.quoted(CORRELATION) + "},"
                // Every rendered run is an order; its status varies. A
                // differential follows the snapshot's element order, and
                // Task's is not alphabetical — the validator refuses an
                // out-of-order element by name.
                + "{\"id\":\"Task.intent\",\"path\":\"Task.intent\",\"min\":1,"
                + "\"fixedCode\":\"order\"},"
                // What it is: the process, and the step within it.
                + "{\"id\":\"Task.code\",\"path\":\"Task.code\",\"min\":1},"
                + "{\"id\":\"Task.code.coding\",\"path\":\"Task.code.coding\","
                + "\"min\":2},"
                // Who holds it or held it last, when anybody has claimed it.
                + "{\"id\":\"Task.owner\",\"path\":\"Task.owner\",\"max\":\"1\"},"
                // The step's declared slots, filled by the run.
                + "{\"id\":\"Task.input.type\",\"path\":\"Task.input.type\","
                + "\"min\":1}]}}";
    }

    private static String originalContentExtension() {
        return "{\"resourceType\":\"StructureDefinition\",\"url\":"
                + Json.quoted(ElementTerminology.ORIGINAL_CONTENT_EXT)
                + ",\"name\":\"DboOriginalContent\",\"status\":\"active\""
                + ",\"kind\":\"complex-type\",\"abstract\":false,\"type\":\"Extension\""
                + ",\"description\":\"What a CodeSystem declared as its content mode before "
                + "this store held its concepts natively.\""
                + ",\"baseDefinition\":\"http://hl7.org/fhir/StructureDefinition/Extension\""
                + ",\"derivation\":\"constraint\""
                + ",\"context\":[{\"type\":\"element\",\"expression\":\"CodeSystem\"}]"
                + ",\"differential\":{\"element\":["
                + "{\"id\":\"Extension\",\"path\":\"Extension\",\"max\":\"1\"},"
                + "{\"id\":\"Extension.url\",\"path\":\"Extension.url\",\"fixedUri\":"
                + Json.quoted(ElementTerminology.ORIGINAL_CONTENT_EXT) + "},"
                + "{\"id\":\"Extension.value[x]\",\"path\":\"Extension.value[x]\""
                + ",\"min\":1,\"type\":[{\"code\":\"code\"}]}]}}";
    }

    /**
     * The definition of the written-under stamp (REQ-DBO-SHAPE-SERVED-BESIDE-
     * THE-CLAIM): a complex extension on {@code Meta} — {@code profile}, the
     * canonical the record declares, and {@code version}, the pack's version
     * of that shape at the moment the record was validated. One per declared
     * profile; re-stated from the store's own fact on every serve, never
     * accumulated.
     */
    private static String shapeStampExtension() {
        return "{\"resourceType\":\"StructureDefinition\",\"url\":"
                + Json.quoted(ElementAncestors.SHAPE_URL)
                + ",\"name\":\"DboShape\",\"status\":\"active\""
                + ",\"kind\":\"complex-type\",\"abstract\":false,\"type\":\"Extension\""
                + ",\"description\":\"The written-under shape stamp: which version of each "
                + "declared profile this record was validated against at the moment it was "
                + "accepted. A fact of the accept event, said by the store that validated it.\""
                + ",\"baseDefinition\":\"http://hl7.org/fhir/StructureDefinition/Extension\""
                + ",\"derivation\":\"constraint\""
                + ",\"context\":[{\"type\":\"element\",\"expression\":\"Meta\"}]"
                // Minimal on purpose, like DboOriginalContent above: a
                // hand-authored slicing differential is exactly the kind of
                // thing the validator litigates, and the sub-extension names
                // (profile, version) are prose this definition describes
                // rather than slices it enforces. The stamp is store-authored
                // on every serve; nothing needs a validator to police it.
                + ",\"differential\":{\"element\":["
                + "{\"id\":\"Extension\",\"path\":\"Extension\"},"
                + "{\"id\":\"Extension.url\",\"path\":\"Extension.url\",\"fixedUri\":"
                + Json.quoted(ElementAncestors.SHAPE_URL) + "}]}}";
    }

    private static String collectableUntilExtension() {
        return "{\"resourceType\":\"StructureDefinition\",\"url\":"
                + Json.quoted(COLLECTABLE_UNTIL)
                + ",\"name\":\"DboCollectableUntil\",\"status\":\"active\""
                + ",\"kind\":\"complex-type\",\"abstract\":false,\"type\":\"Extension\""
                + ",\"description\":\"Until when the application that asked for this task "
                + "may collect what it was given and the versions it produced. The task is "
                + "over either way; the window is a time beside it, and it shuts at this "
                + "instant or when the asker says it is done collecting.\""
                + ",\"baseDefinition\":\"http://hl7.org/fhir/StructureDefinition/Extension\""
                + ",\"derivation\":\"constraint\""
                + ",\"context\":[{\"type\":\"element\",\"expression\":\"Task\"}]"
                + ",\"differential\":{\"element\":["
                + "{\"id\":\"Extension\",\"path\":\"Extension\",\"max\":\"1\"},"
                + "{\"id\":\"Extension.url\",\"path\":\"Extension.url\",\"fixedUri\":"
                + Json.quoted(COLLECTABLE_UNTIL) + "},"
                + "{\"id\":\"Extension.value[x]\",\"path\":\"Extension.value[x]\""
                + ",\"min\":1,\"type\":[{\"code\":\"instant\"}]}]}}";
    }

    /** Which content mode a definition declares. */
    private static String content(List<String> codes) {
        return codes == null ? "not-present" : "complete";
    }

    /** A dbo code system: listed where the codes are dbo's, not-present where they are not. */
    private static String codeSystem(String url, String name, String description,
            List<String> codes) {
        // A version that changes when the VOCABULARY changes and not
        // otherwise, so a bring-up can tell "already published" from
        // "published something else" with one read. Derived from what
        // the definition says rather than from dbo's release number, which
        // moves for reasons a code system does not care about.
        String version = Integer.toHexString(
                (url + '|' + content(codes) + '|' + (codes == null ? "" : String.join(",", codes)))
                        .hashCode());
        StringBuilder json = new StringBuilder("{\"resourceType\":\"CodeSystem\",\"url\":")
                .append(Json.quoted(url)).append(",\"version\":").append(Json.quoted(version))
                .append(",\"name\":").append(Json.quoted(name))
                .append(",\"status\":\"active\",\"description\":")
                .append(Json.quoted(description))
                .append(",\"caseSensitive\":true,\"content\":")
                .append(codes == null ? "\"not-present\"" : "\"complete\"");
        if (codes != null) {
            json.append(",\"count\":").append(codes.size()).append(",\"concept\":[");
            for (int i = 0; i < codes.size(); i++) {
                json.append(i > 0 ? "," : "").append("{\"code\":")
                        .append(Json.quoted(codes.get(i))).append('}');
            }
            json.append(']');
        }
        return json.append('}').toString();
    }

    @Override
    public Optional<String> project(Record record) {
        if (!record.domains().isEmpty() && !record.domains().contains(domain)) {
            return Optional.empty();
        }
        return switch (record.typeName()) {
            case "Run" -> Optional.of(runDocument(record));
            case "AuditEntry" -> Optional.of(auditEvent(record));
            default -> Optional.empty();
        };
    }

    /**
     * A posted {@code Task} read back the way this face renders one: the step
     * from the process and step codings (or a canonical whose last segment
     * is the step id), the scope from the run identifier, the inputs by slot
     * from {@code input} — reference or display, since the render carries
     * the reference as a display. What is not there is left absent, so the
     * engine's own refusals say what is missing by name.
     */
    @Override
    public Optional<PostedRun> readPostedRun(String document) {
        Map<?, ?> posted = (Map<?, ?>) Json.parse(document);
        if (!"Task".equals(posted.get("resourceType"))) {
            return Optional.empty();
        }
        String process = null;
        String step = null;
        if (posted.get("code") instanceof Map<?, ?> code
                && code.get("coding") instanceof List<?> codings) {
            for (Object c : codings) {
                if (c instanceof Map<?, ?> coding) {
                    if (PROCESS.equals(coding.get("system"))) {
                        process = String.valueOf(coding.get("code"));
                    } else if (STEP.equals(coding.get("system"))) {
                        step = String.valueOf(coding.get("code"));
                    }
                }
            }
        }
        String stepId = process != null && step != null ? process + "." + step : null;
        if (stepId == null && posted.get("instantiatesCanonical") instanceof List<?> canonicals
                && !canonicals.isEmpty()) {
            String canonical = String.valueOf(canonicals.get(0));
            stepId = canonical.substring(canonical.lastIndexOf('/') + 1);
        }
        String scope = null;
        if (posted.get("identifier") instanceof List<?> identifiers) {
            for (Object i : identifiers) {
                if (i instanceof Map<?, ?> identifier && RUN.equals(identifier.get("system"))) {
                    scope = String.valueOf(identifier.get("value"));
                }
            }
        }
        if (scope != null && stepId != null && scope.startsWith(stepId + "/")) {
            // The render carries the whole key; a poster may echo it back.
            scope = scope.substring(stepId.length() + 1);
        }
        Map<String, String> inputs = new LinkedHashMap<>();
        if (posted.get("input") instanceof List<?> declared) {
            for (Object i : declared) {
                if (!(i instanceof Map<?, ?> input)) {
                    continue;
                }
                String slot = null;
                if (input.get("type") instanceof Map<?, ?> type
                        && type.get("coding") instanceof List<?> codings) {
                    for (Object c : codings) {
                        if (c instanceof Map<?, ?> coding && RUN_INPUT.equals(coding.get("system"))) {
                            slot = String.valueOf(coding.get("code"));
                        }
                    }
                }
                String reference = null;
                if (input.get("valueReference") instanceof Map<?, ?> value) {
                    reference = value.get("reference") != null
                            ? String.valueOf(value.get("reference"))
                            : value.get("display") != null ? String.valueOf(value.get("display"))
                            : null;
                }
                if (slot != null && reference != null) {
                    inputs.put(slot, reference);
                }
            }
        }
        return Optional.of(new PostedRun(stepId, scope, inputs));
    }

    @Override
    public Optional<Posted> readPosted(String typeName, String document) {
        if (!"AuditEntry".equals(typeName)) {
            return Optional.empty();
        }
        Map<?, ?> posted = (Map<?, ?>) Json.parse(document);
        String targetType = null;
        String targetId = null;
        if (posted.get("entity") instanceof List<?> entities && !entities.isEmpty()
                && entities.get(0) instanceof Map<?, ?> entity
                && entity.get("what") instanceof Map<?, ?> what
                && what.get("reference") != null) {
            String reference = String.valueOf(what.get("reference"));
            int slash = reference.indexOf('/');
            if (slash > 0) {
                targetType = reference.substring(0, slash);
                targetId = reference.substring(slash + 1);
            } else {
                targetType = reference;
            }
        }
        // agent and recorded are DELIBERATELY not read: the machinery stamps
        // who and when, and a posted claim about either is not evidence.
        //
        // Everything ELSE the document said travels whole. A face that reduced
        // it to a code and a target would be answering an R4 client in dbo's
        // vocabulary instead of its own — the poster's coding systems, source,
        // entity and extensions are what makes the answer an AuditEvent it
        // recognises. The engine carries these bytes and never
        // reads them; reading them is this class's, on the way back out.
        return Optional.of(new Posted(firstCode(posted), targetType, targetId,
                document.getBytes(StandardCharsets.UTF_8), forwardedId(posted)));
    }

    /**
     * The stable id the poster gave this event, from {@code meta.tag}.
     *
     * <p>R4 gives {@code AuditEvent} no {@code identifier} element, and
     * stamping one anyway is not a workaround: the version's own parser drops
     * an element the resource does not define, so the write succeeds, the id
     * is silently absent, and the second delivery lands as a duplicate with
     * nothing saying so. {@code meta.tag} is where an id can actually live on
     * this resource, so that is where it is read from.
     *
     * <p>The first tag only. A resource carries tags for several reasons and
     * treating all of them as identity would make two events that merely share
     * a label into one event.
     */
    private static String forwardedId(Map<?, ?> posted) {
        if (!(posted.get("meta") instanceof Map<?, ?> meta)
                || !(meta.get("tag") instanceof List<?> tags) || tags.isEmpty()
                || !(tags.get(0) instanceof Map<?, ?> tag)) {
            return null;
        }
        Object system = tag.get("system");
        Object code = tag.get("code");
        if (code == null || String.valueOf(code).isBlank()) {
            return null;
        }
        // system|code, the token spelling a client would have written the
        // condition in — so what the store dedupes on and what the poster
        // thinks it asked for are the same string.
        return (system == null ? "" : system) + "|" + code;
    }

    // ------------------------------------------------------------------ runs

    /**
     * A run and what it did, as one collection.
     *
     * <p>Items are their own {@code Task}s rather than lines inside the
     * parent's: a person fixes one thing at a time, and a single card saying
     * "two problems" cannot be half done. They are linked by the run's own key
     * rather than by a resolved reference, because the key is what the record
     * is identified by and a document is read where no server may be listening.
     */
    private String runDocument(Record record) {
        StringBuilder json = new StringBuilder(1024)
                .append("{\"resourceType\":\"Bundle\",\"type\":\"collection\",\"entry\":[")
                .append(entry(record, null));
        for (Record child : record.children()) {
            json.append(',').append(entry(child, record.id()));
        }
        return json.append("]}").toString();
    }

    /**
     * One entry, identified by the record's own id.
     *
     * <p>A {@code urn:uuid} rather than a server address: this document is read
     * where no server may be listening, and an entry without an identity is
     * refused by the version's own validator anyway.
     */
    private String entry(Record record, String parentId) {
        return "{\"fullUrl\":\"urn:uuid:" + record.id() + "\",\"resource\":"
                + task(record, parentId) + "}";
    }

    /**
     * A run as a {@code Task}.
     *
     * <p>Each fact the run keeps lands in the element FHIR already has for
     * it: where it stands as {@code status}, who holds it as {@code owner},
     * who may take it and from when as the requested performer and period,
     * and why as {@code statusReason}. {@code businessStatus} carries the
     * milestone a long run reached, which is the step's own word for where
     * the work is.
     */
    private String task(Record record, String parentId) {
        Map<?, ?> run = (Map<?, ?>) Json.parse(new String(record.payload(), StandardCharsets.UTF_8));
        StringBuilder json = new StringBuilder(512)
                .append("{\"resourceType\":\"Task\",\"id\":").append(Json.quoted(record.id()))
                .append(",\"meta\":{\"versionId\":").append(Json.quoted(String.valueOf(record.versionId())));
        if (run.get("at") != null) {
            // The moment this version was written where the run was performed:
            // a place's run keeps its own times when it is handed home.
            json.append(",\"lastUpdated\":").append(Json.quoted(String.valueOf(run.get("at"))));
        }
        json.append('}');
        contained(record, json);
        List<String> extensions = new java.util.ArrayList<>();
        if (run.get("collectUntil") != null) {
            extensions.add("{\"url\":" + Json.quoted(COLLECTABLE_UNTIL) + ",\"valueInstant\":"
                    + Json.quoted(String.valueOf(run.get("collectUntil"))) + "}");
        }
        String key = String.valueOf(run.get("key"));
        if (key.contains(cloud.jengu.dbo.work.WorkModel.AUTHOR_SEPARATOR)) {
            extensions.add("{\"url\":" + Json.quoted(PERFORMED_AT) + ",\"valueString\":"
                    + Json.quoted(key.substring(0, key.indexOf(cloud.jengu.dbo.work.WorkModel.AUTHOR_SEPARATOR))) + "}");
        }
        if (!extensions.isEmpty()) {
            json.append(",\"extension\":[").append(String.join(",", extensions)).append(']');
        }
        json.append(",\"identifier\":[{\"system\":\"").append(RUN).append("\",\"value\":")
                .append(Json.quoted(String.valueOf(run.get("key")))).append('}');
        if (run.get("correlation") != null) {
            // echoed, never parsed — and queryable from the other side for it
            json.append(",{\"system\":\"").append(CORRELATION).append("\",\"value\":")
                    .append(Json.quoted(String.valueOf(run.get("correlation")))).append('}');
        }
        json.append(']');
        json.append(",\"status\":\"").append(run.get("status") != null
                ? String.valueOf(run.get("status")) : "ready").append('"');
        // Where the work is, said the step's own way: the milestone reached,
        // with the derived position as the human reader's text. The position
        // was computed by the store over the step's declared order; nothing
        // here invents a completeness.
        if (run.get("milestone") instanceof Map<?, ?> milestone) {
            String name = String.valueOf(milestone.get("name"));
            long total = milestone.get("total") instanceof Number n ? n.longValue() : 0;
            json.append(",\"businessStatus\":{\"coding\":[{\"system\":\"").append(MILESTONE)
                    .append("\",\"code\":").append(Json.quoted(name)).append("}],\"text\":")
                    .append(Json.quoted(total > 0
                            ? name + ", " + milestone.get("position") + " of " + total
                            : name)).append('}');
        }
        json.append(",\"intent\":\"order\"")
                .append(",\"code\":{\"coding\":[{\"system\":\"").append(PROCESS)
                .append("\",\"code\":").append(Json.quoted(String.valueOf(run.get("process"))))
                .append("},{\"system\":\"").append(STEP).append("\",\"code\":")
                .append(Json.quoted(String.valueOf(run.get("step")))).append("}]}");
        if (run.get("parent") != null) {
            // Both, and for different readers: the reference resolves — an
            // item to the run it belongs to inside this document, a run to the
            // Task its parent is — and the identifier still means something
            // where neither does. A parent this store does not hold is named
            // by its key alone.
            Object parentTask = parentId != null ? "urn:uuid:" + parentId
                    : run.get("parentId") != null ? "Task/" + run.get("parentId") : null;
            json.append(",\"partOf\":[{");
            if (parentTask != null) {
                json.append("\"reference\":").append(Json.quoted(String.valueOf(parentTask)))
                        .append(',');
            }
            json.append("\"identifier\":{\"system\":\"").append(RUN)
                    .append("\",\"value\":").append(Json.quoted(String.valueOf(run.get("parent"))))
                    .append("}}]");
        }
        if (run.get("authored") != null) {
            json.append(",\"authoredOn\":").append(Json.quoted(String.valueOf(run.get("authored"))));
        }
        if (run.get("at") != null) {
            json.append(",\"lastModified\":").append(Json.quoted(String.valueOf(run.get("at"))));
        }
        requester(run, json);
        statusReason(run, json);
        owner(run, json);
        performers(run, json);
        notBefore(run, json);
        note(run, json);
        focus(run, json);
        input(run, json);
        output(run, record, json);
        return json.append('}').toString();
    }

    /**
     * Who holds the task, or held it last: a person as the
     * {@code PractitionerRole} they took it as, an executor as a
     * {@code Device}. A task nobody has taken names no owner, unless it is
     * for one participant alone, which owns it until somebody takes it.
     *
     * <p>The executor is named by what resolution chose: the name identifies
     * it, and the display carries the version and the provider, because a
     * provider can be withdrawn and "which behaviour was that" is the question
     * a year later.
     */
    /**
     * Who asked for the run: a person by the reference their credential named
     * them by, an application as the client it authenticated as. A run the
     * store started itself, or one authored any way but asking, names nobody.
     */
    private static void requester(Map<?, ?> run, StringBuilder json) {
        if (run.get("requester") == null) {
            return;
        }
        String asked = String.valueOf(run.get("requester"));
        json.append(",\"requester\":");
        if (asked.indexOf('/') > 0) {
            json.append("{\"reference\":").append(Json.quoted(asked)).append('}');
        } else {
            json.append("{\"type\":\"Device\",\"identifier\":{\"system\":\"")
                    .append(AUTH_CLIENT_ID).append("\",\"value\":").append(Json.quoted(asked))
                    .append("}}");
        }
    }

    private static void owner(Map<?, ?> run, StringBuilder json) {
        if (run.get("owner") != null) {
            // Named by whoever opened the work, as who holds it: a device it
            // is done at, a person, a team — before what took it, since
            // lasting work is taken by nobody. Named by its identifier, it is
            // FHIR's logical reference: the same holder on every place,
            // whatever id its record has on each.
            String owner = String.valueOf(run.get("owner"));
            int asked = owner.indexOf("?identifier=");
            if (asked > 0) {
                String identifier = owner.substring(asked + "?identifier=".length());
                int bar = identifier.indexOf('|');
                json.append(",\"owner\":{\"type\":").append(Json.quoted(owner.substring(0, asked)))
                        .append(",\"identifier\":{\"system\":")
                        .append(Json.quoted(identifier.substring(0, bar)))
                        .append(",\"value\":").append(Json.quoted(identifier.substring(bar + 1)))
                        .append("}}");
            } else {
                json.append(",\"owner\":{\"reference\":").append(Json.quoted(owner)).append('}');
            }
            return;
        }
        if (run.get("role") != null) {
            json.append(",\"owner\":{\"reference\":")
                    .append(Json.quoted(String.valueOf(run.get("role")))).append('}');
            return;
        }
        if (!(run.get("executor") instanceof Map<?, ?>)) {
            if (run.get("for") instanceof Map<?, ?> addressee && addressee.get("provider") != null) {
                // Handed to the provider and taken by none of its people yet:
                // the provider is the one responsible for it meanwhile.
                json.append(",\"owner\":{\"type\":\"Organization\",\"identifier\":{\"system\":\"")
                        .append(TENANT).append("\",\"value\":")
                        .append(Json.quoted(String.valueOf(addressee.get("provider"))))
                        .append("},\"display\":\"the service provider\"}");
                return;
            }
            if (run.get("for") instanceof Map<?, ?> addressee) {
                // Nobody holds it, and only one participant may: the device
                // it waits for is the one responsible for it meanwhile.
                Object client = addressee.get("client");
                json.append(",\"owner\":{\"type\":\"Device\",\"identifier\":{\"system\":\"")
                        .append(client != null ? AUTH_CLIENT_ID : EXECUTOR)
                        .append("\",\"value\":").append(Json.quoted(String.valueOf(
                                client != null ? client : addressee.get("executor"))))
                        .append('}');
                if (client != null && addressee.get("executor") != null) {
                    json.append(",\"display\":").append(Json.quoted(
                            client + " as " + addressee.get("executor")));
                }
                json.append('}');
            }
            return;
        }
        json.append(",\"owner\":{\"type\":\"Device\"");
        if (run.get("executor") instanceof Map<?, ?> executor) {
            json.append(",\"identifier\":{\"system\":\"").append(EXECUTOR).append("\",\"value\":")
                    .append(Json.quoted(String.valueOf(executor.get("name")))).append('}')
                    .append(",\"display\":").append(Json.quoted(
                            executor.get("name") + " " + executor.get("version")
                                    + " (" + executor.get("provider") + ")"));
        } else {
            json.append(",\"display\":\"dbo\"");
        }
        json.append('}');
    }

    /** Why the task stands as it does — a failure, a fall-through — in words. */
    private void statusReason(Map<?, ?> run, StringBuilder json) {
        if (run.get("statusReason") == null) {
            return;
        }
        String text = Json.quoted(String.valueOf(run.get("statusReason")));
        json.append(requestedIsR4 ? ",\"statusReason\":{\"text\":" + text + "}"
                : ",\"statusReason\":{\"concept\":{\"text\":" + text + "}}");
    }

    /**
     * Who may take the task: automation and a person, or a person alone. A
     * task nobody may take any more — over — says nothing about it.
     */
    private void performers(Map<?, ?> run, StringBuilder json) {
        // Over, or lasting: nobody is to perform it.
        if (!(run.get("performerType") instanceof List<?> eligible) || eligible.isEmpty()
                || "lasting".equals(run.get("kind"))
                || List.of("completed", "failed", "cancelled", "rejected").contains(
                        String.valueOf(run.get("status")))) {
            return;
        }
        StringBuilder each = new StringBuilder();
        for (Object performer : eligible) {
            String concept = "{\"coding\":[{\"system\":\"" + PERFORMER + "\",\"code\":"
                    + Json.quoted(String.valueOf(performer)) + "}]}";
            each.append(each.isEmpty() ? "" : ",")
                    .append(requestedIsR4 ? concept : "{\"concept\":" + concept + "}");
        }
        json.append(requestedIsR4 ? ",\"performerType\":[" : ",\"requestedPerformer\":[")
                .append(each).append(']');
    }

    /** Not before when, for a task held back after a failure that may pass. */
    private void notBefore(Map<?, ?> run, StringBuilder json) {
        if (run.get("notBefore") == null) {
            return;
        }
        String start = Json.quoted(String.valueOf(run.get("notBefore")));
        json.append(requestedIsR4 ? ",\"restriction\":{\"period\":{\"start\":" + start + "}}"
                : ",\"requestedPeriod\":{\"start\":" + start + "}");
    }

    /**
     * What resolution had to say, where a person reads it: why nothing
     * automated took this, or what was refused on the way to the one that did.
     */
    private static void note(Map<?, ?> run, StringBuilder json) {
        if (run.get("note") != null) {
            json.append(",\"note\":[{\"text\":")
                    .append(Json.quoted(String.valueOf(run.get("note")))).append("}]");
        }
    }

    /**
     * What the item was about, as the run named it — an id, a URL, a file.
     *
     * <p>Displayed rather than resolved: an item reference is whatever the work
     * was over, and most of what work is over is not a resource in this store.
     */
    private void focus(Map<?, ?> run, StringBuilder json) {
        if ("lasting".equals(run.get("kind")) && run.get("inputs") instanceof Map<?, ?> slots
                && slots.size() == 1) {
            // Lasting work is FHIR's fulfilment Task: focus is the request it
            // fulfils, which resolves, and the step is what it instantiates.
            String request = Json.quoted(String.valueOf(slots.values().iterator().next()));
            json.append(focusIsABackbone
                    ? ",\"focus\":[{\"valueReference\":{\"reference\":" + request + "}}]"
                    : ",\"focus\":{\"reference\":" + request + "}");
            json.append(",\"instantiatesCanonical\":").append(Json.quoted(
                    "urn:dbo:step:" + run.get("process") + "." + run.get("step")));
            return;
        }
        if (!(run.get("item") instanceof Map<?, ?> item) || item.get("reference") == null) {
            return;
        }
        String display = Json.quoted(String.valueOf(item.get("reference")));
        json.append(focusIsABackbone
                ? ",\"focus\":[{\"valueReference\":{\"display\":" + display + "}}]"
                : ",\"focus\":{\"display\":" + display + "}");
    }

    /**
     * The step's slots, as the run filled them — FHIR's own element
     * for named work parameters, in declaration order.
     *
     * <p>Displayed rather than resolved, exactly as {@code focus} is: an
     * input reference is whatever the work is over, and most of what work is
     * over is not a resource in this store. Resolution is the lane's act, for
     * the runner that claimed the work — a reader of this Task gets the
     * names.
     */
    private static void input(Map<?, ?> run, StringBuilder json) {
        if (!(run.get("inputs") instanceof Map<?, ?> slots) || slots.isEmpty()) {
            return;
        }
        // One input per value a slot holds, in the slot's order. A reference
        // resolves, as a reference; an object given in the request is named by
        // its type and not repeated, because its content is the run's to read
        // in its context and a list of tasks is not that.
        StringBuilder inputs = new StringBuilder();
        slots.forEach((slot, filled) -> {
            for (Object value : filled instanceof List<?> several ? several : List.of(filled)) {
                inputs.append(inputs.isEmpty() ? "" : ",")
                        .append("{\"type\":{\"coding\":[{\"system\":\"").append(RUN_INPUT)
                        .append("\",\"code\":").append(Json.quoted(String.valueOf(slot)))
                        .append("}]},\"valueReference\":");
                if (value instanceof Map<?, ?> given) {
                    inputs.append("{\"display\":").append(Json.quoted("a "
                            + given.get("resourceType") + ", given")).append("}}");
                } else {
                    inputs.append("{\"reference\":").append(Json.quoted(String.valueOf(value)))
                            .append("}}");
                }
            }
        });
        json.append(",\"input\":[").append(inputs).append(']');
    }

    /**
     * The failure, as an outcome the run points at rather than repeats.
     *
     * <p>Two failures land here, and both are somebody's to read. An item's,
     * which a person fixes; and a result the tenant refused, which ended the
     * run — said as an error the asker can act on, in the tenant's own words,
     * because "failed" with no reason would leave them guessing which of a
     * record's twenty elements was the problem.
     */
    private static void contained(Record record, StringBuilder json) {
        Map<?, ?> item = itemOf(record);
        String refused = refusedOf(record);
        if (refused != null) {
            json.append(",\"contained\":[{\"resourceType\":\"OperationOutcome\",\"id\":\"outcome\"")
                    .append(",\"issue\":[{\"severity\":\"error\",\"code\":\"processing\"")
                    .append(",\"diagnostics\":").append(Json.quoted(refused)).append("}]}]");
            return;
        }
        if (item == null) {
            return;
        }
        boolean aPersonsJob = !"unreachable".equals(String.valueOf(item.get("failure")));
        json.append(",\"contained\":[{\"resourceType\":\"OperationOutcome\",\"id\":\"outcome\"")
                .append(",\"issue\":[{\"severity\":\"")
                .append(aPersonsJob ? "error" : "warning")
                .append("\",\"code\":\"").append(aPersonsJob ? "processing" : "transient")
                .append("\",\"diagnostics\":")
                .append(Json.quoted(String.valueOf(item.get("message")))).append("}]}]");
    }

    /** Why the tenant refused the run's result, or null when nothing was refused. */
    private static String refusedOf(Record record) {
        Map<?, ?> run = (Map<?, ?>) Json.parse(
                new String(record.payload(), StandardCharsets.UTF_8));
        return run.get("refused") == null ? null : String.valueOf(run.get("refused"));
    }

    private static Map<?, ?> itemOf(Record record) {
        Map<?, ?> run = (Map<?, ?>) Json.parse(
                new String(record.payload(), StandardCharsets.UTF_8));
        return run.get("item") instanceof Map<?, ?> item ? item : null;
    }

    /**
     * The tally and the outcome, as outputs. What everything did is counts;
     * what somebody must act on is the outcome the item points at, and a child
     * run carries its own — a parent saying "two problems" cannot be half done.
     *
     * <p>And what the run produced, a version each, as versioned references:
     * the result of a step is the counts it kept and the records it wrote, and
     * a reader who asked for the work is owed both. Past the cap a run stops
     * naming versions and keeps counting, so the count is said beside the
     * named ones whenever they are not all of it — a list that silently
     * stopped would read as a step that wrote less. The milestone reached is
     * an output as well as a business status, because "how far did it get"
     * is part of the result of a step that did not finish.
     */
    private static void output(Map<?, ?> run, Record record, StringBuilder json) {
        StringBuilder outputs = new StringBuilder();
        if (run.get("tally") instanceof Map<?, ?> tally) {
            tally.forEach((name, count) -> {
                if (count instanceof Number number) {
                    outputs.append(outputs.isEmpty() ? "" : ",")
                            .append("{\"type\":{\"coding\":[{\"system\":\"").append(TALLY)
                            .append("\",\"code\":").append(Json.quoted(String.valueOf(name)))
                            .append("}]},\"valueInteger\":").append(number.longValue()).append('}');
                }
            });
        }
        if (itemOf(record) != null || refusedOf(record) != null) {
            outputs.append(outputs.isEmpty() ? "" : ",")
                    .append("{\"type\":{\"coding\":[{\"system\":\"").append(RUN_OUTPUT)
                    .append("\",\"code\":\"outcome\"}]},")
                    .append("\"valueReference\":{\"reference\":\"#outcome\"}}");
        }
        if (run.get("produced") instanceof Map<?, ?> produced) {
            int named = 0;
            if (produced.get("versions") instanceof List<?> versions) {
                for (Object version : versions) {
                    // Type/id/version, as the run recorded it, written as the
                    // versioned reference FHIR spells that.
                    String[] parts = String.valueOf(version).split("/");
                    String reference = parts.length == 3
                            ? parts[0] + "/" + parts[1] + "/_history/" + parts[2]
                            : String.valueOf(version);
                    outputs.append(outputs.isEmpty() ? "" : ",")
                            .append(outputCode("produced"))
                            .append("\"valueReference\":{\"reference\":")
                            .append(Json.quoted(reference)).append("}}");
                    named++;
                }
            }
            if (produced.get("counted") instanceof Number counted
                    && counted.longValue() != named) {
                outputs.append(outputs.isEmpty() ? "" : ",")
                        .append(outputCode("produced-count"))
                        .append("\"valueInteger\":").append(counted.longValue()).append('}');
            }
        }
        if (run.get("milestone") instanceof Map<?, ?> milestone) {
            outputs.append(outputs.isEmpty() ? "" : ",")
                    .append(outputCode("milestone"))
                    .append("\"valueString\":")
                    .append(Json.quoted(String.valueOf(milestone.get("name")))).append('}');
        }
        if (!outputs.isEmpty()) {
            json.append(",\"output\":[").append(outputs).append(']');
        }
    }

    /** The opening of one output entry coded in the run's own output vocabulary. */
    private static String outputCode(String code) {
        return "{\"type\":{\"coding\":[{\"system\":\"" + RUN_OUTPUT + "\",\"code\":\""
                + code + "\"}]},";
    }

    // ----------------------------------------------------------------- audit

    /**
     * The native audit record as {@code AuditEvent} (§15.1): the entries are
     * the truth form and this is a view of them, so no personality validation
     * applies and nothing here is ever stored.
     */
    /**
     * An entry a domain contributed, given back in the domain's own words.
     *
     * <p>The poster's document is the answer — its coding systems, its
     * {@code source}, its {@code entity}, its extensions — with the fields the
     * container OWNS stamped over whatever it claimed: {@code id},
     * {@code recorded} and {@code agent}. So a client reads an AuditEvent it
     * recognises, and the two facts it may not assert are visibly the store's
     * (REQ-DBO-POL-ACTOR-FROM-AUTHORITY).
     *
     * <p>Decoded here and nowhere earlier: the bytes are base64 in the record
     * because the engine carries them without a shape, and this is the one
     * place that knows what shape they have.
     */
    @SuppressWarnings("unchecked")
    private String contributedAuditEvent(Map<?, ?> entry, String id) {
        Map<String, Object> document = (Map<String, Object>) Json.parse(new String(
                java.util.Base64.getDecoder().decode(String.valueOf(entry.get("contributed"))),
                StandardCharsets.UTF_8));
        document.put("id", id);
        document.put("recorded", entry.get("at"));
        document.put("agent", agents(entry));
        return Json.render(document);
    }

    /** Who the container observed, and the human it was acting for. */
    private List<Object> agents(Map<?, ?> entry) {
        List<Object> agents = new ArrayList<>();
        Map<String, Object> who = new LinkedHashMap<>();
        who.put("system", AUTH_CLIENT_ID);
        who.put("value", String.valueOf(entry.get("actor")));
        Map<String, Object> identifier = new LinkedHashMap<>();
        identifier.put("identifier", who);
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("who", identifier);
        agent.put("requestor", true);
        agents.add(agent);
        if (entry.get("onBehalfOf") != null) {
            Map<String, Object> reference = new LinkedHashMap<>();
            reference.put("reference", String.valueOf(entry.get("onBehalfOf")));
            Map<String, Object> behalf = new LinkedHashMap<>();
            behalf.put("who", reference);
            behalf.put("requestor", false);
            agents.add(behalf);
        }
        return agents;
    }

    private String auditEvent(Record record) {
        Map<?, ?> entry = (Map<?, ?>) Json.parse(
                new String(record.payload(), StandardCharsets.UTF_8));
        if (entry.get("contributed") != null) {
            return contributedAuditEvent(entry, record.id());
        }
        String interaction = String.valueOf(entry.get("interaction"));
        String code = entry.get("code") != null ? String.valueOf(entry.get("code")) : interaction;
        String action = switch (interaction) {
            case "create" -> "C";
            case "update" -> "U";
            case "delete", "retention-remove" -> "D";
            case "read", "history" -> "R";
            default -> "E";
        };
        StringBuilder json = new StringBuilder("{\"resourceType\":\"AuditEvent\",\"id\":")
                .append(Json.quoted(record.id()));
        String coding = "{\"coding\":[{\"system\":\"" + AUDIT_CODE_SYSTEM + "\",\"code\":\""
                + code + "\"}]}";
        if (auditIsCategorised) {
            json.append(",\"category\":[").append(coding).append(']')
                    .append(",\"code\":").append(coding)
                    .append(",\"action\":\"").append(action).append('"')
                    .append(",\"recorded\":\"").append(entry.get("at")).append('"')
                    .append(",\"outcome\":{\"code\":{\"system\":")
                    .append("\"http://terminology.hl7.org/CodeSystem/audit-event-outcome\"")
                    .append(",\"code\":\"0\"}}");
        } else {
            json.append(",\"type\":{\"system\":\"").append(AUDIT_CODE_SYSTEM)
                    .append("\",\"code\":\"").append(code).append("\"}")
                    .append(",\"action\":\"").append(action).append('"')
                    .append(",\"recorded\":\"").append(entry.get("at")).append('"')
                    .append(",\"outcome\":\"0\"");
        }
        json.append(",\"agent\":[{\"who\":{\"identifier\":{\"system\":\"urn:dbo:auth:client-id\"")
                .append(",\"value\":\"").append(entry.get("actor")).append("\"}},\"requestor\":true}");
        if (entry.get("onBehalfOf") != null) {
            // §16.4: the human the process acted for — the Provenance twin
            json.append(",{\"who\":{\"reference\":\"").append(entry.get("onBehalfOf"))
                    .append("\"},\"requestor\":false}");
        }
        json.append(']');
        if (entry.get("appliance") != null) {
            // Recorded elsewhere and handed here: where it was observed is the
            // place that recorded it, named as its credential names it.
            String site = String.valueOf(entry.get("appliance"));
            json.append(",\"source\":{\"observer\":{\"type\":\"Device\",\"identifier\":{")
                    .append("\"system\":\"").append(AUTH_CLIENT_ID).append("\",\"value\":")
                    .append(Json.quoted(site)).append("},\"display\":").append(Json.quoted(site))
                    .append("}}");
        } else {
            json.append(",\"source\":{\"observer\":{\"display\":\"dbo\"}}");
        }
        if (entry.get("purpose") != null) {
            // What the caller said they needed an identity for, as the
            // standard purpose-of-use coding; named purposeOfEvent where the
            // version still calls it that and authorization where it was
            // renamed. Present only when the entry carries one, and an
            // audience the tenant did not opt in for never sees it.
            json.append(",\"").append(auditIsCategorised ? "authorization" : "purposeOfEvent")
                    .append("\":[{\"coding\":[{\"system\":"
                            + "\"http://terminology.hl7.org/CodeSystem/v3-ActReason\",\"code\":")
                    .append(Json.quoted(String.valueOf(entry.get("purpose")))).append("}]}]");
        }
        StringBuilder entities = new StringBuilder();
        if (entry.get("targetId") != null) {
            entities.append("{\"what\":{\"reference\":\"").append(entry.get("targetType"))
                    .append('/').append(entry.get("targetId")).append('"').append('}');
            if (cloud.jengu.dbo.core.api.HeldTo.CODE.equals(code)
                    && entry.get("detail") instanceof Map<?, ?> detail) {
                // What it was held to before and after IS the event, so it is
                // said on the record it happened to. Other entries keep their
                // detail to the machinery that wrote it.
                entities.append(",\"detail\":[");
                boolean first = true;
                for (Map.Entry<?, ?> said : detail.entrySet()) {
                    if (String.valueOf(said.getValue()).isEmpty()) {
                        continue; // held to nothing, which FHIR has no empty string for
                    }
                    entities.append(first ? "" : ",").append("{\"type\":")
                            .append(auditIsCategorised
                                    ? "{\"text\":" + Json.quoted(String.valueOf(said.getKey()))
                                            + "}"
                                    : Json.quoted(String.valueOf(said.getKey())))
                            .append(",\"valueString\":")
                            .append(Json.quoted(String.valueOf(said.getValue()))).append('}');
                    first = false;
                }
                entities.append(']');
            }
            entities.append('}');
        }
        // One act over many records — a retention pass — names each as an entity of its own.
        if (entry.get("targetIds") instanceof List<?> many) {
            for (Object id : many) {
                entities.append(entities.isEmpty() ? "" : ",").append("{\"what\":{\"reference\":")
                        .append(Json.quoted(entry.get("targetType") + "/" + id)).append("}}");
            }
        }
        if (entry.get("run") != null) {
            // the run this interaction was part of, by the run's own key: what
            // a reader follows back from a record to the work that made it
            entities.append(entities.isEmpty() ? "" : ",")
                    .append("{\"what\":{\"identifier\":{\"system\":\"").append(RUN)
                    .append("\",\"value\":")
                    .append(Json.quoted(String.valueOf(entry.get("run")))).append("}}}");
        }
        if (!entities.isEmpty()) {
            json.append(",\"entity\":[").append(entities).append(']');
        }
        return json.append('}').toString();
    }

    private static String firstCode(Map<?, ?> posted) {
        for (String field : List.of("subtype", "category")) {
            if (posted.get(field) instanceof List<?> list && !list.isEmpty()
                    && list.get(0) instanceof Map<?, ?> concept) {
                String code = codingCode(concept);
                if (code != null) {
                    return code;
                }
            }
        }
        for (String field : List.of("type", "code")) {
            if (posted.get(field) instanceof Map<?, ?> concept) {
                String code = codingCode(concept);
                if (code != null) {
                    return code;
                }
            }
        }
        return "custom";
    }

    private static String codingCode(Map<?, ?> concept) {
        if (concept.get("code") != null) {
            return String.valueOf(concept.get("code"));
        }
        if (concept.get("coding") instanceof List<?> codings && !codings.isEmpty()
                && codings.get(0) instanceof Map<?, ?> coding && coding.get("code") != null) {
            return String.valueOf(coding.get("code"));
        }
        return null;
    }
}
