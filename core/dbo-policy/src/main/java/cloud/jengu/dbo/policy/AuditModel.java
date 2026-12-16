package cloud.jengu.dbo.policy;

import cloud.jengu.dbo.core.api.Envelope;
import cloud.jengu.dbo.core.api.EnvelopeExtractor;
import cloud.jengu.dbo.core.api.EnvelopeValue;
import cloud.jengu.dbo.core.api.Handling;
import cloud.jengu.dbo.core.api.IdentityClass;
import cloud.jengu.dbo.core.api.TypeRegistration;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

/**
 * The audit sibling model (§15.1): entries are REGULAR RECORDS in the
 * tenant's own store — feed-visible, exported with the tenant,
 * pseudonymous by §14 construction (actor + interaction + target ids,
 * never content). Domain {@code audit}, so the accountability stream has
 * its own outbox and its own export.
 */
public final class AuditModel {

    public static final String DOMAIN = "audit";

    /**
     * The system a forwarded entry's own id is claimed under.
     *
     * <p>A site forwards its audit at-least-once and the receiving side
     * makes that effectively-once, which needs the forwarder's id to be an
     * EXCLUSIVE claim in this tenant: the second delivery of one event must
     * find the first rather than land beside it. An entry this store made
     * itself carries no such id and claims nothing.
     */
    public static final String FORWARDED_SYSTEM = "urn:dbo:audit:forwarded";

    /**
     * The type of the store's account of a day of the trail handed to the tenant's archive: the day, the file, its
     * SHA-256 and how many entries it holds. One a day, kept when the day's entries are let go, so what left the store
     * and where it went is said by the store itself.
     */
    public static final String HAND_OFF = "AuditHandOff";

    /** The system a hand-off is known by: its day. */
    public static final String HAND_OFF_SYSTEM = "urn:dbo:audit:handed-off";

    /** The entry's mark that a person did what it records, themselves or through a process acting for them. */
    public static final String BY_A_PERSON = "byAPerson";

    /** The kinds of record a person is, as an entry names who did it or for whom: FHIR's own. */
    static final Set<String> PEOPLE = Set.of("Patient", "Practitioner", "PractitionerRole", "RelatedPerson",
            "Person");

    /** Whether a reference names a person, by the kind of record it names. */
    static boolean person(String reference) {
        int slash = reference == null ? -1 : reference.indexOf('/');
        return slash > 0 && PEOPLE.contains(reference.substring(0, slash));
    }

    private AuditModel() {
    }

    public static List<TypeRegistration> registrations() {
        EnvelopeExtractor extractor = (type, payload) -> {
            Object n = Json.parse(new String(payload, StandardCharsets.UTF_8));
            Envelope e = new Envelope();
            e.value("actor", EnvelopeValue.of(Json.str(n, "actor")));
            e.value("interaction", EnvelopeValue.of(Json.str(n, "interaction")));
            e.value("targetType", EnvelopeValue.of(Json.str(n, "targetType")));
            if (((java.util.Map<?, ?>) n).get("targetId") != null) {
                e.value("targetId", EnvelopeValue.of(Json.str(n, "targetId")));
            }
            // One act over many records names each, and is found by any of them.
            if (((java.util.Map<?, ?>) n).get("targetIds") instanceof java.util.List<?> many) {
                for (Object id : many) {
                    if (id != null) {
                        e.value("targetId", EnvelopeValue.of(String.valueOf(id)));
                    }
                }
            }
            if (((java.util.Map<?, ?>) n).get("run") != null) {
                e.value("run", EnvelopeValue.of(Json.str(n, "run")));
            }
            if (((java.util.Map<?, ?>) n).get("code") != null) {
                e.value("code", EnvelopeValue.of(Json.str(n, "code")));
            }
            if (((java.util.Map<?, ?>) n).get("forwarded") != null) {
                e.identifier(FORWARDED_SYSTEM, Json.str(n, "forwarded"));
            }
            // Where it happened. Only a replicated entry carries it — an
            // entry this store wrote happened here, and saying so on every
            // row would be a constant. Queryable because "who did this, and
            // on which site" is one question, and an operator asking it of a
            // cloud holding four sites' trails cannot answer it from the
            // actor alone.
            if (((java.util.Map<?, ?>) n).get("appliance") != null) {
                e.value("appliance", EnvelopeValue.of(Json.str(n, "appliance")));
            }
            // Whether a person did it, themselves or through a process acting for them. Queryable because
            // "what did people do" is the question most often asked of a trail, and the machinery writes
            // thousands of entries for every one of a person's: asked after reading, it reads them all.
            Object onBehalfOf = ((java.util.Map<?, ?>) n).get("onBehalfOf");
            if (person(Json.str(n, "actor")) || (onBehalfOf != null && person(String.valueOf(onBehalfOf)))) {
                e.value(BY_A_PERSON, EnvelopeValue.of("true"));
            }
            return e;
        };
        // IDENTIFIER rather than INTERNAL, and only barely: the ONLY system
        // that identifies an entry is the forwarder's own id, and an entry
        // this store wrote emits none — so nothing dbo records claims
        // anything, and a forwarded one claims exactly once.
        EnvelopeExtractor handOff = (type, payload) -> {
            Object n = Json.parse(new String(payload, StandardCharsets.UTF_8));
            Envelope e = new Envelope();
            e.identifier(HAND_OFF_SYSTEM, Json.str(n, "day"));
            return e;
        };
        return List.of(new TypeRegistration("AuditEntry", DOMAIN, IdentityClass.IDENTIFIER,
                        Set.of(FORWARDED_SYSTEM), Handling.audit(), extractor, List.of()),
                // Versioned and the store's own: a day found to hold more than was handed off is handed off
                // again, and the account says so.
                new TypeRegistration(HAND_OFF, DOMAIN, IdentityClass.IDENTIFIER, Set.of(HAND_OFF_SYSTEM),
                        Handling.storeAuthored(), handOff, List.of()));
    }

    /**
     * One site's entry, as it arrives at another.
     *
     * <p>Provenance is added and nothing else is touched: what the source
     * recorded travels as the source's bytes, and the two fields put on it
     * here are the two facts the source could not know — which site it
     * turned out to be, from the receiver's point of view, and the claim that
     * makes a second delivery idempotent.
     *
     * <p>The same shape as a mirrored run, which is filed under the site
     * that authored it for the same reason: without the source on the record,
     * two sites' accounts of the same tenant become one indistinguishable
     * pile, and "applied 46 here, 44 there" stops being a question anybody can
     * ask.
     */
    public static byte[] recordedElsewhere(byte[] payload, String site, String claim) {
        Object node = Json.parse(new String(payload, StandardCharsets.UTF_8));
        if (!(node instanceof java.util.Map<?, ?> fields)) {
            throw new IllegalArgumentException("an audit entry arrives as an object");
        }
        java.util.Map<String, Object> stamped = new java.util.LinkedHashMap<>();
        fields.forEach((key, value) -> stamped.put(String.valueOf(key), value));
        stamped.put("appliance", site);
        stamped.put("forwarded", claim);
        return Json.render(stamped).getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] entry(String actor, String interaction, String targetType,
            String targetId, String outcome, String rule) {
        return entry(actor, interaction, targetType, targetId, outcome, rule, null, java.util.Map.of());
    }

    /**
     * One entry for one act over many records of a type — a sweep removing what its rule says — naming each by
     * id. Found by any of them as an entry about one record is, and said once rather than once a record: a sweep
     * of five hundred is one act, and five hundred entries buried what people did.
     */
    public static byte[] about(String actor, String interaction, String targetType,
            java.util.List<String> targetIds, String outcome, String rule) {
        String one = new String(entry(actor, interaction, targetType, null, outcome, rule),
                StandardCharsets.UTF_8);
        StringBuilder ids = new StringBuilder("{\"targetIds\":[");
        for (int i = 0; i < targetIds.size(); i++) {
            ids.append(i == 0 ? "" : ",").append(quoted(targetIds.get(i)));
        }
        ids.append("],\"count\":\"").append(targetIds.size()).append("\",");
        return (ids + one.substring(1)).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * §15.1 custom events: the caller contributes code + coded detail; the
     * ACTOR and TIME are always the machinery's — never parameters here by
     * accident: actor comes from the caller seam upstream.
     */
    public static byte[] entry(String actor, String interaction, String targetType,
            String targetId, String outcome, String rule, String code,
            java.util.Map<String, String> detail) {
        return entry(actor, interaction, targetType, targetId, outcome, rule, code, detail, null);
    }

    /**
     * The same, carrying what a domain contributed in its own words.
     *
     * <p>{@code contributed} is <b>base64 and stays base64</b>: the engine
     * carries it and never reads it. dbo holds a general envelope over its own
     * facts — actor, interaction, target, time — and a tenant's document is
     * not a thing it may learn the shape of.
     */
    public static byte[] entry(String actor, String interaction, String targetType,
            String targetId, String outcome, String rule, String code,
            java.util.Map<String, String> detail, byte[] contributed) {
        return entry(actor, interaction, targetType, targetId, outcome, rule, code,
                detail, contributed, null);
    }

    /**
     * The same, carrying the stable id a forwarder gave this event.
     *
     * <p>It is written into the record rather than kept beside it because the
     * envelope is recomputed from the payload: an id that lived only in the
     * claim would be gone the next time the record was read back.
     */
    public static byte[] entry(String actor, String interaction, String targetType,
            String targetId, String outcome, String rule, String code,
            java.util.Map<String, String> detail, byte[] contributed, String forwarded) {
        // Every value written as a JSON string, escaped: a value may say anything — a reason quoting a setting's
        // name, a path with a backslash — and an entry it broke would leave the act it records unrecorded.
        StringBuilder sb = new StringBuilder("{\"actor\":").append(quoted(actor))
                .append(",\"interaction\":").append(quoted(interaction))
                .append(",\"targetType\":").append(quoted(targetType));
        if (targetId != null) {
            sb.append(",\"targetId\":").append(quoted(targetId));
        }
        if (code != null) {
            sb.append(",\"code\":").append(quoted(code));
        }
        String run = cloud.jengu.dbo.core.api.Caller.run();
        if (run != null) {
            // what this interaction was part of, so a run's own account and the
            // trail of what it did are one join (REQ-DBO-PROC-TRACE-JOIN)
            sb.append(",\"run\":").append(quoted(run));
        }
        String onBehalfOf = cloud.jengu.dbo.core.api.Caller.onBehalfOf();
        if (onBehalfOf != null) {
            sb.append(",\"onBehalfOf\":").append(quoted(onBehalfOf));
        }
        // What the caller said they needed an identity for. Recorded because
        // the purpose is the only part of a disclosure that outlives the
        // request: the read is gone, and "who saw this person, and why" is what
        // somebody asks a year later.
        String purpose = cloud.jengu.dbo.core.api.Disclosure.purpose();
        if (purpose != null) {
            sb.append(",\"purpose\":").append(quoted(purpose));
        }
        // What was matched on, as a fingerprint. Taken rather than read, so it
        // lands on the entry for the search that produced it and on no other.
        String matched = cloud.jengu.dbo.core.api.Disclosure.takeMatched();
        if (matched != null) {
            sb.append(",\"matched\":").append(quoted(matched));
        }
        sb.append(",\"outcome\":").append(quoted(outcome));
        if (rule != null) {
            sb.append(",\"rule\":").append(quoted(rule));
        }
        if (forwarded != null && !forwarded.isBlank()) {
            sb.append(",\"forwarded\":").append(quoted(forwarded));
        }
        if (contributed != null && contributed.length > 0) {
            sb.append(",\"contributed\":").append(quoted(java.util.Base64.getEncoder().encodeToString(contributed)));
        }
        if (!detail.isEmpty()) {
            sb.append(",\"detail\":{");
            boolean first = true;
            for (java.util.Map.Entry<String, String> e : detail.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append(quoted(e.getKey())).append(':').append(quoted(e.getValue()));
            }
            sb.append('}');
        }
        return sb.append(",\"at\":").append(quoted(java.time.Instant.now().toString())).append('}')
                .toString().getBytes(StandardCharsets.UTF_8);
    }

    /** A value as a JSON string: quoted, its quotes, backslashes and control characters escaped. */
    static String quoted(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}
