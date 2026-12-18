package cloud.jengu.dbo.policy;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The tenant's declared regulatory posture (§15): what is remembered about
 * every action, what may never be unwritten, and when data must go.
 * Validated at parse — a tenant with an incoherent policy never comes up.
 */
public record TenantPolicies(
        AuditLevel audit,
        Discipline writeDiscipline,
        Map<String, Discipline> perTypeDiscipline,
        Map<String, Retention> retention,
        Map<String, String> organisationPaths,
        Map<String, Audience> audiences,
        Map<String, ContentKind> content,
        AuditArchive auditArchive,
        AuditArchive runArchive) {

    /** Compatibility shape: no archive for the tenant's finished runs, which stay in the store. */
    public TenantPolicies(AuditLevel audit, Discipline writeDiscipline,
            Map<String, Discipline> perTypeDiscipline, Map<String, Retention> retention,
            Map<String, String> organisationPaths, Map<String, Audience> audiences,
            Map<String, ContentKind> content, AuditArchive auditArchive) {
        this(audit, writeDiscipline, perTypeDiscipline, retention, organisationPaths, audiences, content,
                auditArchive, null);
    }

    /**
     * Where the tenant's trail is handed off before it leaves the store, and how long each keeps it.
     *
     * <p>The store is for the trail that is used: it keeps an entry {@code keepInStore}, searchable. Before that is
     * past the entry is handed, a day to a file, to the archive the tenant names; only an entry handed off is let go,
     * so an archive that is away stops the letting go and loses nothing. The archive's files are let go after
     * {@code keepArchived}, or kept for good where that is not said.
     *
     * @param folder       an absolute path the files are written under, a folder per tenant
     * @param keepInStore  how long an entry stays in the store, a day at least
     * @param keepArchived how long a day's file is kept, no shorter than the store keeps it; null for good
     */
    public record AuditArchive(String folder, Duration keepInStore, Duration keepArchived) {
        public AuditArchive {
            if (folder == null || !folder.startsWith("/")) {
                throw new IllegalArgumentException("the audit archive is a folder named by an absolute path: '"
                        + folder + "' is not");
            }
            if (keepInStore == null || keepInStore.compareTo(Duration.ofDays(1)) < 0) {
                throw new IllegalArgumentException("the audit archive's keepInStore is a day at least: "
                        + keepInStore);
            }
            if (keepArchived != null && keepArchived.compareTo(keepInStore) < 0) {
                throw new IllegalArgumentException("the audit archive's keepArchived (" + keepArchived
                        + ") is shorter than its keepInStore (" + keepInStore + "): a file would go before the "
                        + "entries it holds");
            }
        }
    }

    /** Compatibility shape: no audit archive declared, so the trail stays in the store. */
    public TenantPolicies(AuditLevel audit, Discipline writeDiscipline,
            Map<String, Discipline> perTypeDiscipline, Map<String, Retention> retention,
            Map<String, String> organisationPaths, Map<String, Audience> audiences,
            Map<String, ContentKind> content) {
        this(audit, writeDiscipline, perTypeDiscipline, retention, organisationPaths, audiences, content, null,
                null);
    }

    /**
     * A kind of content the tenant holds whole, and how long each place
     * keeps it.
     *
     * <p><b>Two windows, because the two places keep it for different
     * reasons.</b> A place keeps what it captured until somebody there could
     * still be asked about it; the tenant keeps it for as long as it answers
     * for it. One window would be either too long where the content was
     * captured or too short where it is accounted for.
     *
     * <p>Its own declaration rather than the media type's: the media type is
     * the writer's statement about the format, and the same bytes may be kept
     * for a day or for years.
     *
     * <p><b>Sealed to its window</b>, where the kind says so: content of it
     * that names no person is kept under a key of the tenant's for the kind
     * and the day it was put, and destroying that key once the window has
     * passed for the whole day ends every copy of it — a backup's, a
     * replica's — as erasure ends a person's. Content whose person cannot be
     * told is neither sealed to nobody nor kept plain.
     *
     * <p><b>Read for a purpose</b>, where the kind says so: a reader states
     * why, as a PurposeOfUse code, or is refused. Every read of content of a
     * kind is on the trail as an access entry whether or not it asks.
     *
     * @param keepAtPlace     how long a place of the tenant keeps it after it was put
     * @param keepAtTenant    how long the tenant's origin keeps it after it was put
     * @param sealedToWindow  whether content of it naming no person is sealed to its
     *                        window
     * @param purposeRequired whether reading it needs a stated purpose
     */
    public record ContentKind(Duration keepAtPlace, Duration keepAtTenant,
            boolean sealedToWindow, boolean purposeRequired) {

        /** A kind read without a stated purpose. */
        public ContentKind(Duration keepAtPlace, Duration keepAtTenant, boolean sealedToWindow) {
            this(keepAtPlace, keepAtTenant, sealedToWindow, false);
        }

        /** A kind kept plain where its writer names no person, read without a purpose. */
        public ContentKind(Duration keepAtPlace, Duration keepAtTenant) {
            this(keepAtPlace, keepAtTenant, false, false);
        }

        public ContentKind {
            if (keepAtPlace == null || keepAtTenant == null) {
                throw new IllegalArgumentException("a kind of content says how long a place "
                        + "keeps it and how long the tenant does: keepAtPlace and keepAtTenant");
            }
            if (keepAtPlace.isNegative() || keepAtPlace.isZero() || keepAtTenant.isNegative()
                    || keepAtTenant.isZero()) {
                throw new IllegalArgumentException("content kept for no time at all is content "
                        + "refused: a kind keeps it for longer than nothing");
            }
        }

        /** How long this node keeps content of the kind. */
        public Duration keep(boolean atAPlace) {
            return atAPlace ? keepAtPlace : keepAtTenant;
        }
    }

    /**
     * What one named recipient receives.
     *
     * <p>A declaration rather than a rule the store accumulates. The tenant
     * says, in its configuration, which types an audience is answered about
     * and what a read of one of them reveals; the store reads that and applies
     * it. The distinction matters: a store growing one row per partner becomes
     * a policy engine nobody can audit, while configuration is swept, reviewed
     * and diffed like everything else a tenant declares.
     *
     * @param types   the types this audience is answered about at all. A type
     *                outside the list is not refused loudly — it is simply not
     *                theirs, and an answer that named it would tell them it
     *                exists.
     * @param reveals what a read of one of those types contains, fixed here
     *                rather than asked for.
     */
    public record Audience(java.util.Set<String> types,
            cloud.jengu.dbo.core.api.Disclosure.Mode reveals) {
        public Audience {
            types = java.util.Set.copyOf(types);
            java.util.Objects.requireNonNull(reveals, "reveals");
            if (types.isEmpty()) {
                throw new IllegalArgumentException(
                        "an audience that may see no type at all is a refusal written as a "
                                + "declaration — leave it undeclared instead");
            }
        }
    }

    /** Compatibility shape: no kinds of content declared. */
    public TenantPolicies(AuditLevel audit, Discipline writeDiscipline,
            Map<String, Discipline> perTypeDiscipline, Map<String, Retention> retention,
            Map<String, String> organisationPaths, Map<String, Audience> audiences) {
        this(audit, writeDiscipline, perTypeDiscipline, retention, organisationPaths, audiences,
                Map.of());
    }

    /**
     * Compatibility shape: no audiences declared, so every request is the
     * tenant's own.
     */
    public TenantPolicies(AuditLevel audit, Discipline writeDiscipline,
            Map<String, Discipline> perTypeDiscipline, Map<String, Retention> retention,
            Map<String, String> organisationPaths) {
        this(audit, writeDiscipline, perTypeDiscipline, retention, organisationPaths, Map.of());
    }

    /**
     * Compatibility shape: no organisation partitioning declared.
     */
    public TenantPolicies(AuditLevel audit, Discipline writeDiscipline,
            Map<String, Discipline> perTypeDiscipline, Map<String, Retention> retention) {
        this(audit, writeDiscipline, perTypeDiscipline, retention, Map.of());
    }

    public enum AuditLevel { NONE, WRITES, FULL }

    public enum Discipline { STANDARD, APPEND_ONLY }

    /**
     * Floor and ceiling (§15.3): keepAtLeast ≤ removeAfter, both optional.
     *
     * <p><b>A type's records are not all kept alike.</b> A conversation and a
     * device's message may both be a {@code Communication}, one kept as long as
     * its case and the other for days, so a profile within the type may carry
     * bounds of its own. A record claiming that profile is held to them instead
     * of the type's — not to both, since the type's would hold it to the longer
     * of the two and the profile's would never be met.
     *
     * <p><b>A record may claim two such profiles.</b> It is held to the longer
     * floor, since either profile keeping it is reason enough to keep it, and
     * to the shortest ceiling that still respects that floor. A declaration
     * where two profiles would leave a record with a floor no ceiling of theirs
     * reaches is refused, naming both: it could only be met by breaking one of
     * them. Any two profiles of a type may be claimed together, so each pair is
     * asked, and a declaration no pair breaks is one no larger set breaks.
     *
     * <p><b>A node may let go of what is held elsewhere.</b> A place's disk is
     * small and its tenant holds what it handed home already, so
     * {@code removeAfterHeldElsewhere} removes a record from the node that
     * long after its latest version was marked as held elsewhere — and only
     * then: without a mark it removes nothing. On a place {@code keepAtLeast}
     * is met by the tenant holding the record; anywhere else it holds against
     * this as against everything. A record claiming profiles with one
     * of their own is held to the shortest, as either profile letting it go
     * is reason enough once the floor is met.
     *
     * @param profiles bounds of profiles within the type, by canonical URL
     */
    /**
     * The types retention lets go of, under some rule: what a place waits on
     * its tenant to hold before it can.
     */
    public java.util.Set<String> bounded() {
        java.util.Set<String> bounded = new java.util.TreeSet<>();
        retention.forEach((type, rule) -> {
            if (rule.bounds()) {
                bounded.add(type);
            }
        });
        return bounded;
    }

    public record Retention(Duration keepAtLeast, Duration removeAfter,
            Map<String, Retention> profiles, Duration removeAfterHeldElsewhere) {
        public Retention {
            if (keepAtLeast != null && removeAfter != null && keepAtLeast.compareTo(removeAfter) > 0) {
                throw new IllegalArgumentException(
                        "keepAtLeast exceeds removeAfter — the floor cannot outlast the ceiling");
            }
            profiles = profiles == null ? Map.of() : Map.copyOf(profiles);
            java.util.List<String> named = new java.util.ArrayList<>(
                    new java.util.TreeSet<>(profiles.keySet()));
            for (int i = 0; i < named.size(); i++) {
                for (int j = i + 1; j < named.size(); j++) {
                    java.util.List<String> both = java.util.List.of(named.get(i), named.get(j));
                    Duration floor = floorOf(profiles, both);
                    boolean ceilinged = profiles.get(both.get(0)).removeAfter() != null
                            || profiles.get(both.get(1)).removeAfter() != null;
                    if (ceilinged && ceilingOf(profiles, both, floor) == null) {
                        throw new IllegalArgumentException("a record claiming both "
                                + both.get(0) + " and " + both.get(1) + " is kept at least "
                                + floor + ", and neither removes it after so long: give the "
                                + "one with the floor a ceiling of its own, or the other a "
                                + "longer one");
                    }
                }
            }
        }

        public Retention(Duration keepAtLeast, Duration removeAfter) {
            this(keepAtLeast, removeAfter, Map.of());
        }

        /** Compatibility with callers that predate {@code removeAfterHeldElsewhere}. */
        public Retention(Duration keepAtLeast, Duration removeAfter,
                Map<String, Retention> profiles) {
            this(keepAtLeast, removeAfter, profiles, null);
        }

        /** Whether anything of the type is ever let go: it, or a profile of it, has a ceiling. */
        public boolean bounds() {
            return removeAfter != null || removeAfterHeldElsewhere != null
                    || profiles.values().stream().anyMatch(Retention::bounds);
        }

        /**
         * The bounds a record claiming these of the profiles is held to: the
         * type's own where it claims none of them.
         */
        public Retention heldBy(java.util.Collection<String> claimed) {
            if (claimed.isEmpty()) {
                return new Retention(keepAtLeast, removeAfter, Map.of(), removeAfterHeldElsewhere);
            }
            Duration floor = floorOf(profiles, claimed);
            Duration heldElsewhere = null;
            for (String profile : claimed) {
                Duration own = profiles.get(profile).removeAfterHeldElsewhere();
                if (own != null && (heldElsewhere == null || own.compareTo(heldElsewhere) < 0)) {
                    heldElsewhere = own;
                }
            }
            return new Retention(floor, ceilingOf(profiles, claimed, floor), Map.of(),
                    heldElsewhere);
        }

        private static Duration floorOf(Map<String, Retention> profiles,
                java.util.Collection<String> claimed) {
            Duration floor = null;
            for (String profile : claimed) {
                Duration own = profiles.get(profile).keepAtLeast();
                if (own != null && (floor == null || own.compareTo(floor) > 0)) {
                    floor = own;
                }
            }
            return floor;
        }

        private static Duration ceilingOf(Map<String, Retention> profiles,
                java.util.Collection<String> claimed, Duration floor) {
            Duration ceiling = null;
            for (String profile : claimed) {
                Duration own = profiles.get(profile).removeAfter();
                if (own != null && (floor == null || own.compareTo(floor) >= 0)
                        && (ceiling == null || own.compareTo(ceiling) < 0)) {
                    ceiling = own;
                }
            }
            return ceiling;
        }
    }

    public TenantPolicies {
        perTypeDiscipline = Map.copyOf(perTypeDiscipline);
        retention = Map.copyOf(retention);
        organisationPaths = Map.copyOf(organisationPaths);
        audiences = Map.copyOf(audiences);
        content = Map.copyOf(content);
    }

    /**
     * Which reference element says whose a record is: type name to the
     * reference path holding its owning {@code Organization} — the name the
     * envelope's reference edges carry, which is the <b>SearchParameter
     * code</b> with hyphens as underscores: {@code "service_provider"} for an
     * Encounter, {@code "organization"} for a PractitionerRole. Element names
     * never reach the index, so declaring one would silently partition
     * nothing.
     *
     * <p><b>A type with no declared path is not partitioned</b> and every
     * caller sees it, org-bound or not. Deliberate rather than fail-closed:
     * the undeclared types are the shared ones — terminology, config, the
     * organisation tree itself — and an org-bound clinician who cannot read a
     * CodeSystem cannot work. The declaration is where a tenant says which
     * types are somebody's rather than everybody's.
     */
    public String organisationPathFor(String typeName) {
        return organisationPaths.get(typeName);
    }

    /** What a declaration means by a mode, refused by name when it means nothing. */
    private static cloud.jengu.dbo.core.api.Disclosure.Mode revealsOf(String declared) {
        return switch (declared) {
            case "omit" -> cloud.jengu.dbo.core.api.Disclosure.Mode.OMIT;
            case "include" -> cloud.jengu.dbo.core.api.Disclosure.Mode.INCLUDE;
            case "encrypted" -> cloud.jengu.dbo.core.api.Disclosure.Mode.ENCRYPTED;
            default -> throw new IllegalArgumentException("an audience reveals one of "
                    + "omit, include or encrypted; this one says '" + declared + "'");
        };
    }

    /**
     * These policies with one more audience, unless the tenant already
     * declared that name — a tenant's own word about what a recipient sees
     * beats a default, however sensible.
     */
    public TenantPolicies withAudienceUnlessDeclared(String name, Audience audience) {
        if (audiences.containsKey(name)) {
            return this;
        }
        Map<String, Audience> widened = new LinkedHashMap<>(audiences);
        widened.put(name, audience);
        return new TenantPolicies(audit, writeDiscipline, perTypeDiscipline, retention,
                organisationPaths, widened, content);
    }

    /** The declaration for this audience, or null when nobody declared one. */
    public Audience audience(String name) {
        return name == null ? null : audiences.get(name);
    }

    public static TenantPolicies defaults() {
        return new TenantPolicies(AuditLevel.NONE, Discipline.STANDARD, Map.of(), Map.of());
    }

    public Discipline disciplineFor(String typeName) {
        return perTypeDiscipline.getOrDefault(typeName, writeDiscipline);
    }

    public boolean auditsWrites() {
        return audit != AuditLevel.NONE;
    }

    public boolean auditsReads() {
        return audit == AuditLevel.FULL;
    }

    /** Human-readable summary for the capability statement (§15.4). */
    public String describe() {
        return "audit=" + audit.name().toLowerCase()
                + "; writeDiscipline=" + writeDiscipline.name().toLowerCase().replace('_', '-')
                + (retention.isEmpty() ? "" : "; retention=" + retention.size() + " type rule(s)")
                + (content.isEmpty() ? "" : "; content=" + content.size() + " kind(s)");
    }

    /**
     * Parses the spec's policy blocks:
     * {@code "audit":{"level":"writes"}, "writeDiscipline":{"default":"append-only",
     * "perType":{"Task":"standard"}}, "retention":{"perType":{"Encounter":
     * {"keepAtLeast":"P10Y","removeAfter":"P30Y","profiles":{"https://example.org/x":
     * {"removeAfter":"P7D"}},"removeAfterHeldElsewhere":"P30D"}}}, "content":{"analyser-message":
     * {"keepAtPlace":"P7D","keepAtTenant":"P90D","sealed":"window","purpose":"required"}}}
     * — all optional.
     */
    @SuppressWarnings("unchecked")
    public static TenantPolicies parse(Object specRoot) {
        Map<String, Object> root = (Map<String, Object>) specRoot;
        AuditLevel audit = AuditLevel.NONE;
        AuditArchive auditArchive = null;
        AuditArchive runArchive = null;
        // The tenant's finished runs, kept in the store a while and handed to its archive the same way.
        if (root.get("runs") instanceof Map<?, ?> runsBlock && runsBlock.get("archive") instanceof Map<?, ?> archive) {
            runArchive = new AuditArchive(archive.get("folder") == null ? null : String.valueOf(archive.get("folder")),
                    archive.get("keepInStore") == null ? null : period(String.valueOf(archive.get("keepInStore"))),
                    archive.get("keepArchived") == null ? null : period(String.valueOf(archive.get("keepArchived"))));
        }
        if (root.get("audit") instanceof Map<?, ?> auditBlock
                && auditBlock.get("archive") instanceof Map<?, ?> archive) {
            auditArchive = new AuditArchive(archive.get("folder") == null ? null
                    : String.valueOf(archive.get("folder")),
                    archive.get("keepInStore") == null ? null
                            : period(String.valueOf(archive.get("keepInStore"))),
                    archive.get("keepArchived") == null ? null
                            : period(String.valueOf(archive.get("keepArchived"))));
        }
        if (root.get("audit") instanceof Map<?, ?> auditBlock) {
            audit = switch (String.valueOf(auditBlock.get("level"))) {
                case "none" -> AuditLevel.NONE;
                case "writes" -> AuditLevel.WRITES;
                case "full" -> AuditLevel.FULL;
                default -> throw new IllegalArgumentException(
                        "unknown audit level: " + auditBlock.get("level"));
            };
        }
        Discipline discipline = Discipline.STANDARD;
        Map<String, Discipline> perType = new LinkedHashMap<>();
        if (root.get("writeDiscipline") instanceof Map<?, ?> wd) {
            if (wd.get("default") != null) {
                discipline = disciplineOf(String.valueOf(wd.get("default")));
            }
            if (wd.get("perType") instanceof Map<?, ?> overrides) {
                overrides.forEach((type, value) ->
                        perType.put(String.valueOf(type), disciplineOf(String.valueOf(value))));
            }
        }
        Map<String, Retention> retention = new LinkedHashMap<>();
        if (root.get("retention") instanceof Map<?, ?> rt
                && rt.get("perType") instanceof Map<?, ?> perTypeRetention) {
            perTypeRetention.forEach((type, value) -> {
                Map<String, Object> rule = (Map<String, Object>) value;
                Map<String, Retention> profiles = new LinkedHashMap<>();
                if (rule.get("profiles") instanceof Map<?, ?> perProfile) {
                    perProfile.forEach((url, bounds) -> {
                        String profile = String.valueOf(url);
                        if (profile.isBlank() || profile.contains("|")) {
                            // A record claiming any version of the profile is held
                            // to its bounds, so a rule naming one version would
                            // read as if the others were not.
                            throw new IllegalArgumentException("retention of " + type
                                    + " names a profile by its canonical URL without a "
                                    + "version: '" + profile + "' is not one");
                        }
                        Map<String, Object> own = (Map<String, Object>) bounds;
                        try {
                            profiles.put(profile, bounds(own));
                        } catch (IllegalArgumentException wrong) {
                            throw new IllegalArgumentException("retention of " + type + " in "
                                    + profile + ": " + wrong.getMessage(), wrong);
                        }
                    });
                }
                Retention own = bounds(rule);
                try {
                    retention.put(String.valueOf(type),
                            new Retention(own.keepAtLeast(), own.removeAfter(), profiles,
                                    own.removeAfterHeldElsewhere()));
                } catch (IllegalArgumentException wrong) {
                    throw new IllegalArgumentException("retention of " + type + ": "
                            + wrong.getMessage(), wrong);
                }
            });
        }
        Map<String, String> organisationPaths = new LinkedHashMap<>();
        if (root.get("organisations") instanceof Map<?, ?> org
                && org.get("perType") instanceof Map<?, ?> perTypeOrg) {
            perTypeOrg.forEach((type, path) ->
                    organisationPaths.put(String.valueOf(type), String.valueOf(path)));
        }
        Map<String, Audience> audiences = new LinkedHashMap<>();
        if (root.get("disclosure") instanceof Map<?, ?> disclosure
                && disclosure.get("perAudience") instanceof Map<?, ?> perAudience) {
            perAudience.forEach((name, value) -> {
                Map<String, Object> rule = (Map<String, Object>) value;
                java.util.Set<String> types = new java.util.LinkedHashSet<>();
                if (rule.get("types") instanceof java.util.List<?> declared) {
                    declared.forEach(t -> types.add(String.valueOf(t)));
                }
                audiences.put(String.valueOf(name),
                        new Audience(types, revealsOf(String.valueOf(rule.get("reveals")))));
            });
        }
        Map<String, ContentKind> content = new LinkedHashMap<>();
        if (root.get("content") instanceof Map<?, ?> kinds) {
            kinds.forEach((name, value) -> {
                String kind = String.valueOf(name);
                if (!KIND.matcher(kind).matches()) {
                    throw new IllegalArgumentException("a kind of content is named in lower "
                            + "case, letters, digits and hyphens: '" + kind + "' is not");
                }
                Map<String, Object> rule = value instanceof Map<?, ?> said
                        ? (Map<String, Object>) said : Map.of();
                Object sealed = rule.get("sealed");
                if (sealed != null && !"window".equals(sealed)) {
                    throw new IllegalArgumentException("content '" + kind + "' is sealed to "
                            + "'window' or not at all; it says '" + sealed + "'");
                }
                Object purpose = rule.get("purpose");
                if (purpose != null && !"required".equals(purpose)) {
                    throw new IllegalArgumentException("content '" + kind + "' is read for a "
                            + "purpose that is 'required' or for none; it says '" + purpose
                            + "'");
                }
                try {
                    content.put(kind, new ContentKind(
                            rule.get("keepAtPlace") != null
                                    ? period(String.valueOf(rule.get("keepAtPlace"))) : null,
                            rule.get("keepAtTenant") != null
                                    ? period(String.valueOf(rule.get("keepAtTenant"))) : null,
                            sealed != null, purpose != null));
                } catch (IllegalArgumentException wrong) {
                    throw new IllegalArgumentException("content '" + kind + "': "
                            + wrong.getMessage(), wrong);
                }
            });
        }
        return new TenantPolicies(audit, discipline, perType, retention, organisationPaths,
                audiences, content, auditArchive, runArchive);
    }

    private static Retention bounds(Map<String, Object> rule) {
        return new Retention(
                rule.get("keepAtLeast") != null
                        ? period(String.valueOf(rule.get("keepAtLeast"))) : null,
                rule.get("removeAfter") != null
                        ? period(String.valueOf(rule.get("removeAfter"))) : null,
                Map.of(),
                rule.get("removeAfterHeldElsewhere") != null
                        ? period(String.valueOf(rule.get("removeAfterHeldElsewhere"))) : null);
    }

    private static final java.util.regex.Pattern KIND =
            java.util.regex.Pattern.compile("[a-z][a-z0-9-]*");

    /**
     * ISO-8601, time- or date-based: {@code PT1H}, {@code P30D}, {@code P10Y}.
     * Calendar units normalise conservatively (year=365d, month=30d) —
     * retention ceilings are policy horizons, not calendar arithmetic.
     */
    private static Duration period(String value) {
        try {
            return Duration.parse(value);
        } catch (java.time.format.DateTimeParseException notADuration) {
            try {
                java.time.Period p = java.time.Period.parse(value);
                return Duration.ofDays(p.getYears() * 365L + p.getMonths() * 30L + p.getDays());
            } catch (java.time.format.DateTimeParseException e) {
                throw new IllegalArgumentException("invalid retention period: " + value, e);
            }
        }
    }

    private static Discipline disciplineOf(String value) {
        return switch (value) {
            case "standard" -> Discipline.STANDARD;
            case "append-only" -> Discipline.APPEND_ONLY;
            default -> throw new IllegalArgumentException("unknown write discipline: " + value);
        };
    }
}
