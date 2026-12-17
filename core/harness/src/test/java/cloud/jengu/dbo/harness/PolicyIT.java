package cloud.jengu.dbo.harness;

import cloud.jengu.dbo.core.api.Caller;
import cloud.jengu.dbo.core.api.Criteria;
import cloud.jengu.dbo.core.api.EnvelopeValue;
import cloud.jengu.dbo.core.api.PolicyViolationException;
import cloud.jengu.dbo.core.api.PutRequest;
import cloud.jengu.dbo.core.api.PutResult;
import cloud.jengu.dbo.core.api.StoredObject;
import cloud.jengu.dbo.fhir.common.FhirTypeConfig;
import cloud.jengu.dbo.fhir.r4.R4Personality;
import cloud.jengu.dbo.maintenance.TenantExport;
import cloud.jengu.dbo.maintenance.TenantImport;
import cloud.jengu.dbo.policy.AuditModel;
import cloud.jengu.dbo.policy.PolicyObjectStore;
import cloud.jengu.dbo.policy.RetentionSweep;
import cloud.jengu.dbo.policy.TenantPolicies;
import cloud.jengu.dbo.postgres.PgChangeFeed;
import cloud.jengu.dbo.postgres.PgObjectStore;
import cloud.jengu.dbo.tenant.TenantSpec;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §15: audit entries are regular pseudonymous records riding their
 * own outbox with the actor from the caller seam; append-only discipline
 * rejects tombstones naming the policy; retention removes expired objects
 * from state AND history (audited), and a restored pre-sweep archive comes
 * up already swept.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PolicyIT {

    static PostgreSQLContainer<?> postgres;
    static String jdbcUrl;
    static PGSimpleDataSource ds;
    static PgObjectStore engine;
    static PolicyObjectStore store;
    static TenantPolicies policies;
    static byte[] ownerKey = new byte[32];

    @BeforeAll
    void up() {
        postgres = SharedPostgres.get();
        jdbcUrl = SharedPostgres.urlFor("PolicyIT");
        ds = new PGSimpleDataSource();
        ds.setUrl(jdbcUrl);
        ds.setUser(postgres.getUsername());
        ds.setPassword(postgres.getPassword());
        new SecureRandom().nextBytes(ownerKey);

        policies = TenantPolicies.parse(Map.of(
                "audit", Map.of("level", "writes"),
                "writeDiscipline", Map.of("default", "append-only", "perType", Map.of("Task", "standard")),
                "retention", Map.of("perType", Map.of(
                        "Observation", Map.of("keepAtLeast", "P7D", "removeAfter", "P30D")))));

        R4Personality personality = new R4Personality(List.of(
                FhirTypeConfig.internal("Observation"),
                FhirTypeConfig.internal("Task"),
                FhirTypeConfig.internal("DocumentReference"),
                FhirTypeConfig.internal("Communication")));
        List<cloud.jengu.dbo.core.api.TypeRegistration> registrations =
                new ArrayList<>(personality.registrations());
        registrations.addAll(AuditModel.registrations());
        // the sweep is a run, and a run is a record in this tenant's store
        registrations.addAll(cloud.jengu.dbo.work.WorkModel.registrations());
        engine = new PgObjectStore(ds, registrations);
        store = new PolicyObjectStore(engine, policies);
    }

    @AfterAll
    void down() {
        Caller.clear();
    }

    private static byte[] observation(String code) {
        return ("{\"resourceType\":\"Observation\",\"status\":\"final\",\"code\":{\"text\":\""
                + code + "\"}}").getBytes(StandardCharsets.UTF_8);
    }

    /** Incoherent policies never parse: floor above ceiling, unknown levels. */
    @Test
    @Order(1)
    @Proving({DboPromises.POL_DECLARATIVE_RETENTION, DboPromises.POL_DECLARED_AT_CONFIGURATION})
    void incoherentPoliciesAreRejectedAtParse() {
        assertThrows(IllegalArgumentException.class, () -> TenantPolicies.parse(Map.of(
                "retention", Map.of("perType", Map.of("Observation",
                        Map.of("keepAtLeast", "P10Y", "removeAfter", "P30D"))))));
        assertThrows(IllegalArgumentException.class, () -> TenantPolicies.parse(Map.of(
                "audit", Map.of("level", "verbose"))));
        assertThrows(IllegalArgumentException.class, () -> TenantSpec.parse("""
                {"code":"halb","face":"r4","writeDiscipline":{"default":"immutable"},
                 "types":[{"name":"Task","identity":"internal","handling":"operational"}]}"""));
    }

    /** Writes are audited with the caller's identity; the audit stream is its own outbox. */
    @Test
    @Order(2)
    @Proving({DboPromises.POL_ACTOR_FROM_AUTHORITY, DboPromises.POL_AUDIT_AS_RECORDS})
    void writesAreAuditedWithTheActor() {
        Caller.set("lab-engine");
        PutResult created = store.put(PutRequest.create("Observation", observation("Hb")));
        Caller.clear();

        List<StoredObject> entries = store.select(Criteria.of("AuditEntry"));
        assertEquals(1, entries.size());
        String entry = new String(entries.get(0).payload(), StandardCharsets.UTF_8);
        assertTrue(entry.contains("\"actor\":\"lab-engine\"")
                && entry.contains("\"interaction\":\"create\"")
                && entry.contains(created.id()), entry);

        // feed-visible on the audit domain's own outbox
        assertEquals(1, new PgChangeFeed(ds, AuditModel.DOMAIN).read(null, 10).items().size());

        // reads are NOT audited at level=writes
        store.get("Observation", created.id());
        assertEquals(1, store.select(Criteria.of("AuditEntry")).size());
    }

    /** Append-only rejects tombstones naming the policy; per-type override stays standard. */
    @Test
    @Order(3)
    @Proving(DboPromises.POL_APPEND_ONLY_DISCIPLINE)
    void appendOnlyRejectsTombstonesButOverridesApply() {
        PutResult observation = store.put(PutRequest.create("Observation", observation("Na")));
        PolicyViolationException refusal = assertThrows(PolicyViolationException.class,
                () -> store.delete("Observation", observation.id(), null));
        assertTrue(refusal.getMessage().contains("append-only"), "the error names the policy");

        // correction is supersession — updates stay legal
        store.put(PutRequest.update("Observation", observation.id(), 1, observation("Na-corrected")));

        // Task is declared standard: tombstoning works
        PutResult task = store.put(PutRequest.create("Task",
                "{\"resourceType\":\"Task\",\"status\":\"requested\"}".getBytes(StandardCharsets.UTF_8)));
        store.delete("Task", task.id(), null);
    }

    /** §15.1: the trail is open upward, closed downward. */
    @Test
    @Order(5)
    @Proving({DboPromises.POL_AUDIT_UNCONDITIONALLY_APPEND_ONLY,
            DboPromises.POL_CUSTOM_AUDIT_EVENTS})
    void customEventsAreStampedAndTheTrailIsUntouchable() {
        Caller.set("visits-engine");
        String entryId = store.recordCustom("report-released", "DocumentReference", "doc-1",
                Map.of("channel", "portal"));
        Caller.clear();
        String entry = new String(store.get("AuditEntry", entryId).orElseThrow().payload(),
                StandardCharsets.UTF_8);
        assertTrue(entry.contains("\"actor\":\"visits-engine\"")
                && entry.contains("\"code\":\"report-released\"")
                && entry.contains("\"channel\":\"portal\""), entry);

        // closed downward: no direct writes, no deletes — under ANY discipline
        assertThrows(PolicyViolationException.class, () -> store.put(PutRequest.create(
                "AuditEntry", entry.getBytes(StandardCharsets.UTF_8))));
        PolicyViolationException refusal = assertThrows(PolicyViolationException.class,
                () -> store.delete("AuditEntry", entryId, null));
        assertTrue(refusal.getMessage().contains("unconditionally append-only"));
    }

    /** §15.3: expired objects leave state AND history; the removal is audited, the data is not retained. */
    @Test
    @Order(6)
    @Proving({DboPromises.POL_DECLARATIVE_RETENTION, DboPromises.POL_POLICY_REPLAY_ON_RESTORE,
            DboPromises.POL_RETENTION_SWEEP, DboPromises.PROC_TRACE_JOIN,
            DboPromises.POL_A_SWEEP_IS_ONE_ENTRY_NAMING_WHAT_IT_REMOVED})
    void retentionRemovesExpiredObjectsAndAuditsTheRemoval() throws Exception {
        PutResult old = store.put(PutRequest.create("Observation", observation("Vana")));
        backdate(old.id(), "45 days");
        PutResult older = store.put(PutRequest.create("Observation", observation("Vanem")));
        backdate(older.id(), "46 days");
        // archive BEFORE the sweep, with the aged timestamps — the
        // come-up-already-swept candidate
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        TenantExport.export(ds, R4Personality.DOMAIN, ownerKey, archive);

        cloud.jengu.dbo.work.Runs runs = new cloud.jengu.dbo.work.Runs(engine);
        RetentionSweep sweep = new RetentionSweep(ds, R4Personality.DOMAIN, policies, store, runs);
        assertTrue(sweep.sweepOnce() >= 1);

        // The count went somewhere. A sweep is one durable run per scope,
        // found rather than started, and what it removed is a checkpoint on it
        // — not a return value handed to a caller who has already gone.
        cloud.jengu.dbo.work.Run swept = runs.byKey(
                RetentionSweep.PROCESS + "/" + RetentionSweep.STEP + "/" + R4Personality.DOMAIN)
                .orElseThrow(() -> new AssertionError("the sweep left no run"));
        assertEquals(cloud.jengu.dbo.work.RunKind.SWEEP, swept.kind());
        assertTrue(swept.tally().getOrDefault("removed", 0L) >= 1,
                "the sweep's own account of what it removed: " + swept.tally());
        assertFalse(swept.needsAPerson(), "nothing went wrong, so nobody is holding it");
        sweep.sweepOnce();
        assertEquals(cloud.jengu.dbo.work.RunKind.SWEEP, runs.byKey(swept.key()).orElseThrow().kind());

        // REQ-DBO-PROC-TRACE-JOIN: from the run to what it did. The removals
        // are reachable from the sweep rather than only from the ids they name,
        // which is the difference between an account and a pile of records.
        List<StoredObject> produced = store.select(
                Criteria.of("AuditEntry").eq("run", EnvelopeValue.of(swept.key())));
        assertFalse(produced.isEmpty(), "the sweep's own audit records are not reachable from it");
        String trail = produced.stream()
                .map(e -> new String(e.payload(), StandardCharsets.UTF_8))
                .reduce("", String::concat);
        assertTrue(trail.contains("retention-remove") && trail.contains(old.id()),
                "and they name what was removed: " + trail);

        assertTrue(store.get("Observation", old.id()).isEmpty(), "expired object gone from state");
        assertEquals(0, store.history("Observation", old.id()).size(), "and from history");
        String audit = store.select(Criteria.of("AuditEntry")).stream()
                .map(e -> new String(e.payload(), StandardCharsets.UTF_8))
                .reduce("", String::concat);
        assertTrue(audit.contains("retention-remove") && audit.contains("removeAfter=")
                && audit.contains(old.id()), "the removal is audited with the rule");
        assertTrue(!audit.contains("Vana"), "the audit never retains the removed data");

        // One act, one entry: the pass that removed both says so once, naming
        // each, and is found by either as an entry about one record is.
        List<StoredObject> aboutOld = store.select(Criteria.of("AuditEntry")
                .eq("interaction", EnvelopeValue.of("retention-remove"))
                .eq("targetId", EnvelopeValue.of(old.id())));
        List<StoredObject> aboutOlder = store.select(Criteria.of("AuditEntry")
                .eq("interaction", EnvelopeValue.of("retention-remove"))
                .eq("targetId", EnvelopeValue.of(older.id())));
        assertEquals(1, aboutOld.size(), "the removal is not one entry found by the record's id");
        assertEquals(aboutOld.get(0).id(), aboutOlder.isEmpty() ? null : aboutOlder.get(0).id(),
                "the two records one pass removed are not named by one entry");

        // a restored pre-sweep archive comes up already swept: restore, sweep at bring-up
        CoSignedArchive.over(archive.toByteArray(), ownerKey)
                .restoreFidelityInto(ds, R4Personality.DOMAIN, ownerKey);
        assertTrue(store.get("Observation", old.id()).isPresent(), "restore brings the bytes back");
        sweep.sweepOnce();
        assertTrue(store.get("Observation", old.id()).isEmpty(),
                "bring-up sweep re-applies policy before serving");
    }

    /**
     * Content of a kind goes when its window passes, by the window of the
     * node it is on, and only content of a kind does.
     */
    @Test
    @Order(7)
    @Proving(DboPromises.POL_CONTENT_IS_OF_A_DECLARED_KIND)
    void contentGoesWhenItsKindsWindowPasses() throws Exception {
        TenantPolicies kinds = TenantPolicies.parse(Map.of(
                "audit", Map.of("level", "writes"),
                "content", Map.of("analyser-message",
                        Map.of("keepAtPlace", "P1D", "keepAtTenant", "P30D"))));
        PolicyObjectStore audited = new PolicyObjectStore(engine, kinds);
        cloud.jengu.dbo.core.api.BlobStore blobs = new cloud.jengu.dbo.postgres.PgBlobStore(ds);
        byte[] garbled = "MSH|^~\\&|ANALYSER|vana-sõnum".getBytes(StandardCharsets.UTF_8);
        String week = blobs.put(garbled, "x-application/hl7-v2+er7", null, "analyser-message");
        String season = blobs.put(garbled, "x-application/hl7-v2+er7", null, "analyser-message");
        String kindless = blobs.put(garbled, "text/plain");
        backdateContent(week, "3 days");
        backdateContent(season, "45 days");
        backdateContent(kindless, "45 days");
        assertEquals("analyser-message", blobs.get(week).orElseThrow().kind(),
                "the kind it was put under is not kept with it");

        cloud.jengu.dbo.work.Runs runs = new cloud.jengu.dbo.work.Runs(engine);
        new RetentionSweep(ds, R4Personality.DOMAIN, kinds, audited, runs, false).sweepOnce();
        assertTrue(blobs.get(season).isEmpty(), "content past the tenant's window was kept");
        assertTrue(blobs.get(week).isPresent(),
                "the tenant removed content inside its window, by a place's window");
        assertTrue(blobs.get(kindless).isPresent(), "content of no kind was removed");

        new RetentionSweep(ds, R4Personality.DOMAIN, kinds, audited, runs, true).sweepOnce();
        assertTrue(blobs.get(week).isEmpty(), "a place kept content past its own window");
        assertTrue(blobs.get(kindless).isPresent(), "content of no kind was removed");

        String audit = store.select(Criteria.of("AuditEntry")).stream()
                .map(e -> new String(e.payload(), StandardCharsets.UTF_8))
                .reduce("", String::concat);
        assertTrue(audit.contains(season) && audit.contains(week)
                        && audit.contains("kind=analyser-message"),
                "a removal of content is not audited by its key and kind: " + audit);
        assertFalse(audit.contains("vana-sõnum"), "the audit kept what the content held");
    }

    /** Incoherent kinds of content never parse. */
    @Test
    @Order(8)
    @Proving(DboPromises.POL_CONTENT_IS_OF_A_DECLARED_KIND)
    void aKindSaysBothWindows() {
        IllegalArgumentException halfSaid = assertThrows(IllegalArgumentException.class,
                () -> TenantPolicies.parse(Map.of("content", Map.of("analyser-message",
                        Map.of("keepAtTenant", "P30D")))));
        assertTrue(halfSaid.getMessage().contains("analyser-message")
                && halfSaid.getMessage().contains("keepAtPlace"), halfSaid.getMessage());
        assertThrows(IllegalArgumentException.class, () -> TenantPolicies.parse(Map.of(
                "content", Map.of("Analyser Message",
                        Map.of("keepAtPlace", "P1D", "keepAtTenant", "P30D")))));
        assertThrows(IllegalArgumentException.class, () -> TenantPolicies.parse(Map.of(
                "content", Map.of("analyser-message",
                        Map.of("keepAtPlace", "PT0S", "keepAtTenant", "P30D")))));
    }

    /**
     * A device's message and a conversation are both a Communication, and only
     * the message goes after days: a profile within the type is held to its own
     * bounds, whatever version a record claims, and the rest of the type to the
     * type's.
     */
    @Test
    @Order(9)
    @Proving({DboPromises.POL_RETENTION_MAY_NAME_A_PROFILE,
            DboPromises.POL_A_REMOVAL_NAMES_ITS_PROFILE})
    void aDevicesMessageGoesBeforeTheConversationsOfItsType() throws Exception {
        String deviceMessage = "https://example.org/fhir/StructureDefinition/device-message";
        TenantPolicies byProfile = TenantPolicies.parse(Map.of(
                "audit", Map.of("level", "writes"),
                "retention", Map.of("perType", Map.of("Communication", Map.of(
                        "removeAfter", "P365D",
                        "profiles", Map.of(deviceMessage, Map.of("removeAfter", "P7D")))))));
        PolicyObjectStore audited = new PolicyObjectStore(engine, byProfile);
        String message = audited.put(PutRequest.create("Communication",
                communication("analüsaatori teade", deviceMessage + "|1.0"))).id();
        String recent = audited.put(PutRequest.create("Communication",
                communication("värske teade", deviceMessage))).id();
        String conversation = audited.put(PutRequest.create("Communication",
                communication("vestlus õega"))).id();
        String longAgo = audited.put(PutRequest.create("Communication",
                communication("ammune vestlus"))).id();
        backdate(message, "30 days");
        backdate(recent, "3 days");
        backdate(conversation, "30 days");
        backdate(longAgo, "400 days");

        new RetentionSweep(ds, R4Personality.DOMAIN, byProfile, audited,
                new cloud.jengu.dbo.work.Runs(engine)).sweepOnce();

        assertTrue(store.get("Communication", message).isEmpty()
                        && store.history("Communication", message).isEmpty(),
                "a device's message past its profile's ceiling was kept");
        assertTrue(store.get("Communication", recent).isPresent(),
                "a device's message inside its profile's ceiling was removed");
        assertTrue(store.get("Communication", conversation).isPresent(),
                "a conversation was removed by the profile's ceiling");
        assertTrue(store.get("Communication", longAgo).isEmpty(),
                "a conversation past the type's ceiling was kept");

        String audit = store.select(Criteria.of("AuditEntry")).stream()
                .map(e -> new String(e.payload(), StandardCharsets.UTF_8))
                .reduce("", String::concat);
        assertTrue(audit.contains(message) && audit.contains("profile=" + deviceMessage),
                "the removal under the profile does not name it: " + audit);
        assertTrue(audit.contains(longAgo), "the removal under the type is not on the trail");
        assertFalse(audit.contains("analüsaatori teade"), "the audit kept what the record held");

        IllegalArgumentException versioned = assertThrows(IllegalArgumentException.class,
                () -> TenantPolicies.parse(Map.of("retention", Map.of("perType", Map.of(
                        "Communication", Map.of("profiles", Map.of(deviceMessage + "|1.0",
                                Map.of("removeAfter", "P7D"))))))));
        assertTrue(versioned.getMessage().contains(deviceMessage + "|1.0"),
                versioned.getMessage());
    }

    /**
     * A record claiming two profiles is kept while either floor holds it, and
     * goes by the shortest ceiling that respects the floor; two profiles whose
     * bounds no record could meet together are refused by name.
     */
    @Test
    @Order(10)
    @Proving(DboPromises.POL_TWO_PROFILES_HOLD_A_RECORD_TO_THE_LONGER_FLOOR)
    void aRecordOfTwoProfilesIsKeptWhileEitherHoldsIt() throws Exception {
        String deviceMessage = "https://example.org/fhir/StructureDefinition/device-message";
        String ofACase = "https://example.org/fhir/StructureDefinition/of-a-case";
        String reviewed = "https://example.org/fhir/StructureDefinition/reviewed";
        TenantPolicies byProfile = TenantPolicies.parse(Map.of(
                "audit", Map.of("level", "writes"),
                "retention", Map.of("perType", Map.of("Communication", Map.of(
                        "profiles", Map.of(
                                deviceMessage, Map.of("removeAfter", "P7D"),
                                ofACase, Map.of("keepAtLeast", "P30D", "removeAfter", "P365D"),
                                reviewed, Map.of("removeAfter", "P90D")))))));
        PolicyObjectStore audited = new PolicyObjectStore(engine, byProfile);
        String heldByItsCase = audited.put(PutRequest.create("Communication",
                communication("seadme teade juhtumis", deviceMessage, ofACase))).id();
        String pastItsCase = audited.put(PutRequest.create("Communication",
                communication("vana seadme teade juhtumis", ofACase, deviceMessage + "|2.0")))
                .id();
        String reviewedInACase = audited.put(PutRequest.create("Communication",
                communication("läbi vaadatud juhtumis", ofACase, reviewed))).id();
        backdate(heldByItsCase, "100 days");
        backdate(pastItsCase, "400 days");
        backdate(reviewedInACase, "100 days");

        new RetentionSweep(ds, R4Personality.DOMAIN, byProfile, audited,
                new cloud.jengu.dbo.work.Runs(engine)).sweepOnce();

        assertTrue(store.get("Communication", heldByItsCase).isPresent(),
                "a device's message its case still holds went by the device's ceiling");
        assertTrue(store.get("Communication", pastItsCase).isEmpty(),
                "a record of two profiles past every ceiling respecting its floor was kept");
        assertTrue(store.get("Communication", reviewedInACase).isEmpty(),
                "a record of two profiles was not held to the shorter of their ceilings that "
                        + "respects the floor");
        String audit = store.select(Criteria.of("AuditEntry")).stream()
                .map(e -> new String(e.payload(), StandardCharsets.UTF_8))
                .reduce("", String::concat);
        assertTrue(audit.contains(reviewedInACase) && audit.contains("profile=" + ofACase)
                        && audit.contains("profile=" + reviewed),
                "the removal does not name both profiles: " + audit);

        IllegalArgumentException unmeetable = assertThrows(IllegalArgumentException.class,
                () -> TenantPolicies.parse(Map.of("retention", Map.of("perType", Map.of(
                        "Communication", Map.of("profiles", Map.of(
                                ofACase, Map.of("keepAtLeast", "P30D"),
                                deviceMessage, Map.of("removeAfter", "P7D"))))))));
        assertTrue(unmeetable.getMessage().contains(ofACase)
                        && unmeetable.getMessage().contains(deviceMessage)
                        && unmeetable.getMessage().contains("Communication"),
                unmeetable.getMessage());
        TenantPolicies.parse(Map.of("retention", Map.of("perType", Map.of(
                "Communication", Map.of("profiles", Map.of(
                        ofACase, Map.of("keepAtLeast", "P30D"),
                        reviewed, Map.of("removeAfter", "P90D")))))));
    }

    private static byte[] communication(String text, String... profiles) {
        String claimed = java.util.Arrays.stream(profiles)
                .filter(java.util.Objects::nonNull)
                .map(p -> "\"" + p + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        return ("{\"resourceType\":\"Communication\",\"status\":\"completed\""
                + (claimed.isEmpty() ? "" : ",\"meta\":{\"profile\":[" + claimed + "]}")
                + ",\"payload\":[{\"contentString\":\"" + text + "\"}]}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private void backdateContent(String key, String interval) throws Exception {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE state.blob SET written_at = "
                     + "now() - interval '" + interval + "' WHERE key = ?::uuid")) {
            ps.setString(1, key);
            assertEquals(1, ps.executeUpdate(), "no content to backdate under " + key);
        }
    }

    private void backdate(String id, String interval) throws Exception {
        try (Connection c = ds.getConnection()) {
            for (String sql : List.of(
                    "UPDATE state.r4_data SET last_updated = now() - interval '" + interval + "' WHERE id = ?::uuid",
                    "UPDATE history.r4_history SET last_updated = now() - interval '" + interval + "' WHERE id = ?::uuid")) {
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, id);
                    ps.executeUpdate();
                }
            }
        }
    }

    @Test
    @Order(90)
    @org.junit.jupiter.api.DisplayName("a pass over a kind of content past its window is one entry on the trail, "
            + "naming each it removed")
    @Proving(DboPromises.POL_A_SWEEP_IS_ONE_ENTRY_NAMING_WHAT_IT_REMOVED)
    void aPassOverContentIsOneEntryNamingEachItRemoved() throws Exception {
        cloud.jengu.dbo.postgres.PgBlobStore blobs = new cloud.jengu.dbo.postgres.PgBlobStore(ds);
        List<String> keys = List.of(blobs.put(new byte[] {1}, "text/plain", null, "swept-message"),
                blobs.put(new byte[] {2}, "text/plain", null, "swept-message"),
                blobs.put(new byte[] {3}, "text/plain", null, "swept-message"));
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE state.blob SET written_at = now() - interval '3 days' WHERE key = ANY(?)")) {
            ps.setArray(1, c.createArrayOf("uuid", keys.stream().map(java.util.UUID::fromString).toArray()));
            assertEquals(3, ps.executeUpdate());
        }
        TenantPolicies content = new TenantPolicies(TenantPolicies.AuditLevel.WRITES,
                TenantPolicies.Discipline.STANDARD, Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of("swept-message", new TenantPolicies.ContentKind(java.time.Duration.ofDays(1),
                        java.time.Duration.ofDays(1), false, false)));
        PolicyObjectStore trail = new PolicyObjectStore(engine, content);
        new RetentionSweep(ds, R4Personality.DOMAIN, content, trail, new cloud.jengu.dbo.work.Runs(engine))
                .sweepOnce();

        List<StoredObject> entries = new ArrayList<>();
        for (String key : keys) {
            entries.addAll(engine.select(Criteria.of("AuditEntry")
                    .eq("interaction", EnvelopeValue.of("retention-remove"))
                    .eq("targetId", EnvelopeValue.of(key))));
        }
        assertEquals(3, entries.size(), "not every file removed is found by its key");
        assertEquals(1, entries.stream().map(StoredObject::id).distinct().count(),
                "the files one pass removed are not named by one entry");
        assertTrue(new String(entries.getFirst().payload(), StandardCharsets.UTF_8)
                .contains("kind=swept-message"), "the entry does not say the rule");
    }
}
