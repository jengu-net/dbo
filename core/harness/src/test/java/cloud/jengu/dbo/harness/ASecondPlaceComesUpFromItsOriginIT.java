package cloud.jengu.dbo.harness;

import cloud.jengu.dbo.asking.Asking;
import cloud.jengu.dbo.asking.Ongoing;
import cloud.jengu.dbo.work.RunInitiator;
import cloud.jengu.dbo.work.Status;

import cloud.jengu.dbo.auth.TenantAuthority;
import cloud.jengu.dbo.core.api.PutRequest;
import cloud.jengu.dbo.core.api.feed.FeedChunk;
import cloud.jengu.dbo.core.api.feed.FeedItem;
import cloud.jengu.dbo.core.api.feed.FeedSelection;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.runner.http.HttpLane;
import cloud.jengu.dbo.runner.transport.Calls;
import cloud.jengu.dbo.runner.transport.Place;
import cloud.jengu.dbo.runner.transport.PlaceCalls;
import cloud.jengu.dbo.core.api.Criteria;
import cloud.jengu.dbo.core.api.EnvelopeValue;
import cloud.jengu.dbo.tenant.FleetRegister;
import cloud.jengu.dbo.fleet.Credentials;
import cloud.jengu.dbo.fleet.FleetReader;
import cloud.jengu.dbo.fleet.Node;
import cloud.jengu.dbo.fleet.Reading;
import cloud.jengu.dbo.tenant.LocalDatabasePerTenantProvisioner;
import cloud.jengu.dbo.tenant.TenantRuntimeManager;
import cloud.jengu.dbo.tenant.TenantSpec;
import cloud.jengu.dbo.tenant.TenantState;
import cloud.jengu.dbo.tenant.api.RegisterStanding;
import cloud.jengu.dbo.core.process.StepDeclaration;
import cloud.jengu.dbo.runner.Lane;
import cloud.jengu.dbo.runner.Outcome;
import cloud.jengu.dbo.sync.Lanes;
import cloud.jengu.dbo.work.Declarations;
import cloud.jengu.dbo.work.Run;
import cloud.jengu.dbo.work.RunKind;
import cloud.jengu.dbo.work.RunSlot;
import cloud.jengu.dbo.work.Runs;
import cloud.jengu.dbo.work.Executor;
import cloud.jengu.dbo.work.Scope;
import cloud.jengu.dbo.work.WorkModel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A clinic served in the cloud and, as a second place of itself, on a site:
 * two nodes, the site's only connection to the cloud a lane held with a
 * credential that holds a place and nothing else.
 *
 * <p>The cloud runs the face root, a county the clinic takes its
 * organisations from, and the clinic. The site runs the clinic alone, from
 * the same declaration, and none of the upstreams it names.
 *
 * <p><b>A world of its own, and bring-up is why.</b> What is asserted is how
 * a tenant comes up — from where, with what, and with the link down — and
 * that is read off nodes while they bring tenants up. A site is also a
 * second node, which the sample world is not.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ASecondPlaceComesUpFromItsOriginIT {

    private static final String ROOT = "saar-r4";
    private static final String COUNTY = "vallamaa";
    private static final String CLINIC = "jaam";

    /** What the clinic names its benches by, at home and on the site alike. */
    private static final String BENCHES = "urn:dbo-test:bench";
    /** What the clinic names its analysers by. */
    private static final String ANALYSERS = "urn:dbo-test:analyser";

    /**
     * The clinic as declared, on both nodes alike: taking its owner's
     * configuration, as the declaration a site is handed says it does.
     */
    private static final String CLINIC_DECLARATION = """
            {"code":"%s","face":"r4","audit":{"level":"writes"},
             "configuration":{"ref":"main"},
             "content":{"analyser-message":{"keepAtPlace":"P1D","keepAtTenant":"P30D"}},
             "dependencies":[{"name":"%s","face":true,
                              "types":["StructureDefinition","SearchParameter","ValueSet","CodeSystem"]},
                             {"name":"%s","types":["Organization","CodeSystem"]}],
             "steps":[{"code":"%s","slots":{"specimen":"Observation"},
                       "writes":["Observation","Device","Basic","Specimen","Media","Group"]},
                      {"code":"jaam.lab.order","slots":{"order":"Reference(Observation)"},
                       "lasts":true},
                      {"code":"jaam.lab.decide","slots":{"result":"Reference(Media)"},
                       "writes":["Media"]},
                      {"code":"jaam.lab.release","slots":{"result":"Reference(Media)"},
                       "starts":{"change":"Media?identifier=urn:dbo-test:specimen|media-released&status=completed",
                                 "keep":"P1D","where":"places"}},
                      {"code":"jaam.lab.calibrate",
                       "starts":{"every":"0 * * * * *","missed":"skip","keep":"P1D",
                                 "where":"places"}}],
             "types":[
              {"name":"StructureDefinition","identity":"canonical","handling":"replicated"},
              {"name":"SearchParameter","identity":"canonical","handling":"replicated"},
              {"name":"ValueSet","identity":"canonical","handling":"replicated"},
              {"name":"CodeSystem","identity":"canonical","handling":"replicated"},
              {"name":"Organization","identity":"internal","handling":"replicated"},
              {"name":"Observation","identity":"internal","handling":"operational"},
              {"name":"Patient","identity":"internal","handling":"operational"},
              {"name":"Location","identity":"identifier","systems":["%s"],
               "handling":"operational"},
              {"name":"Device","identity":"identifier","systems":["%s"],
               "handling":"operational"},
              {"name":"Group","identity":"identifier","systems":["urn:dbo-test:panel"],
               "handling":"operational"},
              {"name":"Basic","identity":"internal","handling":"projected-config"},
              {"name":"Specimen","identity":"internal","handling":"operational"},
              {"name":"Media","identity":"internal","handling":"operational"},
              {"name":"Practitioner","identity":"internal","handling":"operational"},
              {"name":"PractitionerRole","identity":"internal","handling":"operational"}],
             "retention":{"perType":{"Specimen":{"removeAfter":"PT2S"},
                                     "Media":{"keepAtLeast":"P10Y",
                                              "removeAfterHeldElsewhere":"PT5S"},
                                     "Group":{"removeAfterHeldElsewhere":"PT5S"}}}}"""
            .formatted(CLINIC, ROOT, COUNTY, "jaam.lab.record", BENCHES, ANALYSERS);

    /**
     * The clinic as its origin declares it on a deployment with a provider:
     * its orders handed to the provider. The cloud here has none and would
     * refuse it, so only the site is handed this one.
     */
    private static final String HANDING_DECLARATION = CLINIC_DECLARATION.replace(
            "\"lasts\":true}", "\"lasts\":true,\"handsTo\":\"provider\"}");

    /** The step the site performs on its own runners: a result captured from an instrument. */
    private static final String RECORD = "jaam.lab.record";

    /** The face root, declared alike on both nodes: the site reads its face from its own. */
    private static final String ROOT_DECLARATION = """
            {"code":"%s","face":"r4","faceRoot":true,"audit":{"level":"none"},
             "types":[
              {"name":"StructureDefinition","identity":"canonical","handling":"operational"},
              {"name":"SearchParameter","identity":"canonical","handling":"operational"},
              {"name":"ValueSet","identity":"canonical","handling":"operational"},
              {"name":"CodeSystem","identity":"canonical","handling":"operational"}]}"""
            .formatted(ROOT);

    static final HttpClient http = HttpClient.newHttpClient();
    static Path cloudDir;
    static Path siteDir;
    static LocalDatabasePerTenantProvisioner cloudDatabases;
    static LocalDatabasePerTenantProvisioner siteDatabases;
    /**
     * The site's own database server. A tenant's database is named by its
     * code alone, so two places of one tenant on one server would be one
     * database — and a site never shares the cloud's server anyway.
     */
    static PostgreSQLContainer<?> siteServer;
    static TenantRuntimeManager cloud;
    static TenantRuntimeManager site;
    static HttpLane lane;

    @BeforeAll
    void up() throws Exception {
        PostgreSQLContainer<?> postgres = SharedPostgres.get();
        cloudDir = Files.createTempDirectory("dbo-place-cloud");
        siteDir = Files.createTempDirectory("dbo-place-site");
        cloudDatabases = new LocalDatabasePerTenantProvisioner(
                SharedPostgres.urlFor("ASecondPlaceComesUpFromItsOriginIT_cloud"),
                postgres.getUsername(), postgres.getPassword());
        siteServer = new PostgreSQLContainer<>("postgres:17-alpine");
        siteServer.start();
        siteDatabases = new LocalDatabasePerTenantProvisioner(siteServer.getJdbcUrl(),
                siteServer.getUsername(), siteServer.getPassword());
        cloud = node(cloudDir, cloudDatabases);

        Files.writeString(cloudDir.resolve(ROOT + ".json"), ROOT_DECLARATION);
        Files.writeString(cloudDir.resolve(COUNTY + ".json"), """
                {"code":"%s","face":"r4","zoneRoot":true,"audit":{"level":"none"},
                 "types":[{"name":"Organization","identity":"internal","handling":"operational"},
                          {"name":"CodeSystem","identity":"canonical","handling":"operational"}]}"""
                .formatted(COUNTY));
        Files.writeString(cloudDir.resolve(CLINIC + ".json"), CLINIC_DECLARATION);
        UntilServed.scan(cloud, ROOT, COUNTY);
        UntilServed.scan(cloud, CLINIC);
        assertEquals(TenantState.State.SERVING, stateOf(cloud, CLINIC),
                "the cloud's clinic did not apply its owner's configuration: "
                        + cloud.troubles().get(CLINIC));

        // What the clinic takes from the county, and what it authors itself.
        assertEquals(201, post(cloud, COUNTY, "Organization",
                "{\"resourceType\":\"Organization\",\"name\":\"Tartu maakonna haigla\"}"));
        assertEquals(201, post(cloud, CLINIC, "Patient",
                "{\"resourceType\":\"Patient\",\"gender\":\"female\"}"));
        // A definition that is not the face, behind it in the clinic's feed:
        // the clinic took its face first, so this comes after every face row.
        assertEquals(201, post(cloud, COUNTY, "CodeSystem", codeSystem("visit-kinds")));
        cloud.syncRound();

        cloud.authority(CLINIC).ensureClient("site", "site-secret", List.of("place"));
        // Held, and fetched again before it expires, as a host's client does:
        // a secret is slow to check on purpose, and asking on every read would
        // measure that rather than the place.
        lane = HttpLane.to(URI.create(base(cloud, CLINIC) + "/work"),
                new HeldToken(() -> clientToken(cloud, CLINIC, "site", "site-secret")), CLINIC,
                "site",
                new Executor("site", "1", "example.site", Scope.BASELINE));

        site = node(siteDir, siteDatabases);
        site.servesAPlaceOf(CLINIC);
        site.readsItsOriginThrough(CLINIC, connected());
        Files.writeString(siteDir.resolve(ROOT + ".json"), ROOT_DECLARATION);
        UntilServed.scan(site, ROOT);
        Files.writeString(siteDir.resolve(CLINIC + ".json"), HANDING_DECLARATION);
        long began = System.currentTimeMillis();
        UntilServed.scan(site, CLINIC);
        System.out.println("MEASURED a place's first bring-up from its origin: "
                + (System.currentTimeMillis() - began) + "ms");
    }

    @AfterAll
    void down() {
        for (TenantRuntimeManager node : new TenantRuntimeManager[] {site, cloud}) {
            if (node != null) {
                node.close();
            }
        }
        if (cloudDatabases != null) {
            SuiteDatabases.retire(cloudDatabases);
        }
        if (siteServer != null) {
            siteServer.stop();
        }
    }

    @Test
    @Order(1)
    @DisplayName("the site's clinic came up from the cloud's clinic alone: it validates against "
            + "the face, holds the county's organisation, and holds none of the clinic's own "
            + "patients")
    @Proving({DboPromises.SYNC_A_PLACE_COMES_UP_FROM_ITS_ORIGIN,
            DboPromises.SYNC_A_PLACE_TAKES_ITS_FACE_FROM_A_ROOT_BESIDE_IT})
    void aPlaceComesUpFromItsOrigin() throws Exception {
        assertTrue(read(site, CLINIC, "Organization").contains("Tartu maakonna haigla"),
                "the county's organisation did not reach the site");
        String aPatient = "\"resourceType\":\"Patient\"";
        assertTrue(read(cloud, CLINIC, "Patient").contains(aPatient),
                "the cloud's clinic does not hold the patient this asserts the site lacks");
        assertTrue(!read(site, CLINIC, "Patient").contains(aPatient),
                "a patient the clinic authored reached the site by type");
        assertEquals(422, post(site, CLINIC, "Observation",
                "{\"resourceType\":\"Observation\",\"status\":\"nonesuch\"}"),
                "the site's clinic validates against nothing");
        assertEquals(201, post(site, CLINIC, "Observation", """
                {"resourceType":"Observation","status":"final",
                 "code":{"coding":[{"system":"http://loinc.org","code":"8867-4"}]}}"""),
                "the site's clinic refused a write of its own");
    }

    @Test
    @Order(0)
    @DisplayName("the site's clinic, declared as taking its owner's configuration, came up "
            + "serving and not degraded, with nothing of that configuration to apply there")
    @Proving(DboPromises.SYNC_A_PLACE_LEAVES_ITS_OWNERS_CONFIGURATION_TO_ITS_ORIGIN)
    void aPlaceLeavesItsOwnersConfigurationToItsOrigin() {
        assertEquals(TenantState.State.SERVING, stateOf(site, CLINIC),
                "the site's clinic is not serving as itself: " + site.troubles().get(CLINIC));
    }

    @Test
    @Order(0)
    @DisplayName("the site's clinic, whose declaration hands its orders to the provider, came up "
            + "serving them as its own, and asking it to hand one over is answered as not here")
    @Proving(DboPromises.SYNC_A_PLACE_LEAVES_HANDING_WORK_OVER_TO_ITS_ORIGIN)
    void aPlaceLeavesHandingWorkOverToItsOrigin() throws Exception {
        assertTrue(HANDING_DECLARATION.contains("\"handsTo\":\"provider\""),
                "the site was not handed a declaration that hands work over");
        assertEquals(TenantState.State.SERVING, stateOf(site, CLINIC),
                "the site's clinic is not serving: " + site.troubles().get(CLINIC));
        HttpResponse<String> written = http.send(HttpRequest.newBuilder(
                        URI.create(base(site, CLINIC) + "/fhir/Observation"))
                        .header("Authorization", "Bearer " + writer(site, CLINIC))
                        .header("Content-Type", "application/fhir+json")
                        .POST(HttpRequest.BodyPublishers.ofString(OBSERVATION)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, written.statusCode(), written.body());
        java.util.regex.Matcher id = java.util.regex.Pattern.compile("\"id\":\"([^\"]+)\"")
                .matcher(written.body());
        assertTrue(id.find(), written.body());
        site.authority(CLINIC).ensureClient("orders", "orders-secret", List.of("work"));
        String orders = clientToken(site, CLINIC, "orders", "orders-secret");

        HttpResponse<String> handed = order(id.group(1), ",\"for\":{\"provider\":true}",
                orders);
        assertEquals(409, handed.statusCode(), handed.body());
        assertTrue(handed.body().contains("not_here"),
                "asking a place to hand work over was not answered as not here: "
                        + handed.body());
        HttpResponse<String> kept = order(id.group(1), "", orders);
        assertEquals(201, kept.statusCode(),
                "the site's clinic does not open its orders as its own: " + kept.body());
    }

    /** An order opened at the site's clinic over an observation it holds. */
    private static HttpResponse<String> order(String observation, String more, String token)
            throws Exception {
        return http.send(HttpRequest.newBuilder(
                        URI.create(base(site, CLINIC) + "/step/jaam.lab.order"))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"inputs\":{\"order\":"
                                + "\"Observation/" + observation + "\"}" + more + "}")).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @Order(2)
    @DisplayName("what arrived from the origin is the site's to serve and not to change")
    @Proving({DboPromises.SYNC_A_PLACE_COMES_UP_FROM_ITS_ORIGIN, DboPromises.SYNC_PROVENANCE_COPIES})
    void whatArrivedIsNotTheSitesToChange() throws Exception {
        assertNotEquals(201, post(site, CLINIC, "Organization",
                "{\"resourceType\":\"Organization\",\"name\":\"written on the site\"}"),
                "the site wrote a type its origin replicates to it");
    }

    @Test
    @Order(3)
    @DisplayName("the site holds the definitions behind its origin's face, and one published "
            + "upstream later reaches it on a later round")
    @Proving(DboPromises.SYNC_A_PLACE_TAKES_ITS_FACE_FROM_A_ROOT_BESIDE_IT)
    void aPlaceKeepsItsDefinitionsFromItsOrigin() throws Exception {
        assertTrue(holds(cloud, "visit-kinds"),
                "the cloud's clinic does not hold the definition this asserts the site took");
        assertTrue(holds(site, "visit-kinds"),
                "the site came up without the definitions behind its origin's face");

        assertEquals(201, post(cloud, COUNTY, "CodeSystem", codeSystem("referral-kinds")));
        cloud.syncRound();
        assertTrue(holds(cloud, "referral-kinds"),
                "the cloud's clinic does not hold the definition this asserts the site takes");
        site.syncRound();

        assertTrue(holds(site, "referral-kinds"),
                "a definition published upstream after the site came up never reached it");
    }

    @Test
    @Order(4)
    @DisplayName("what the site does is in its tenant's trail in the cloud, as the site recorded "
            + "it and named as the site's")
    @Proving(DboPromises.SYNC_A_PLACE_HANDS_ITS_TRAIL_TO_ITS_TENANT)
    void whatTheSiteDoesReachesTheTenantsTrail() throws Exception {
        assertEquals(201, post(site, CLINIC, "Observation", """
                {"resourceType":"Observation","status":"final","code":{"text":"on-the-trail"},
                 "identifier":[{"system":"%s","value":"on-the-trail"}]}""".formatted(LABELS)));
        String written = only(site, "Observation?identifier=" + LABELS + "|on-the-trail")
                .path("id").asText();

        site.syncRound();

        // Its own write, asked by the record: the trail is read newest first,
        // and a round writes more of its own than one page holds.
        List<com.fasterxml.jackson.databind.JsonNode> here = writesOfObservations(site,
                "entity=Observation/" + written);
        List<com.fasterxml.jackson.databind.JsonNode> there =
                writesOfObservations(cloud, "site=site&entity=Observation/" + written);
        assertTrue(!here.isEmpty(),
                "the site recorded nothing of its own writes, so there was nothing to hand");
        assertEquals(asRecorded(here), asRecorded(there),
                "the cloud does not hold the site's writes as the site recorded them");
        for (com.fasterxml.jackson.databind.JsonNode event : there) {
            assertEquals("site", event.path("source").path("observer").path("identifier")
                    .path("value").asText(), "an entry from the site is not named as the site's");
        }
    }

    @Test
    @Order(5)
    @DisplayName("with its origin away the site serves what it holds, and carries on from where "
            + "it acknowledged once it can read again")
    @Proving(DboPromises.SYNC_A_PLACE_SERVES_WHAT_IT_HOLDS_WHILE_ITS_ORIGIN_IS_AWAY)
    void aPlaceServesWhileItsOriginIsAway() throws Exception {
        site.readsItsOriginThrough(CLINIC, null);
        assertEquals(201, post(cloud, COUNTY, "Organization",
                "{\"resourceType\":\"Organization\",\"name\":\"Elva perearstikeskus\"}"));
        cloud.syncRound();
        site.syncRound();

        String whileAway = read(site, CLINIC, "Organization");
        assertTrue(whileAway.contains("Tartu maakonna haigla"), "the site stopped serving");
        assertTrue(!whileAway.contains("Elva perearstikeskus"),
                "the site read its origin with synchronisation off");

        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();

        assertTrue(read(site, CLINIC, "Organization").contains("Elva perearstikeskus"),
                "the site did not catch up once it could read its origin again");
    }

    @Test
    @Order(6)
    @DisplayName("a site that was cut off hands what it recorded meanwhile once it is back, all of "
            + "it and each entry once, even when it hands its whole trail again")
    @Proving({DboPromises.SYNC_A_PLACE_HANDS_ITS_TRAIL_TO_ITS_TENANT,
            DboPromises.PROC_AUDIT_REPLICATES_AS_RECORDED})
    void aSiteCatchesUpWithoutGapsOrDuplicates() throws Exception {
        int before = writesOfObservations(cloud, "site=site").size();
        site.readsItsOriginThrough(CLINIC, null);
        for (int write = 0; write < 3; write++) {
            assertEquals(201, post(site, CLINIC, "Observation", OBSERVATION));
        }
        site.syncRound();
        assertEquals(before, writesOfObservations(cloud, "site=site").size(),
                "the site handed its trail while it was cut off");

        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();

        List<com.fasterxml.jackson.databind.JsonNode> caughtUp =
                writesOfObservations(cloud, "site=site");
        assertEquals(before + 3, caughtUp.size(),
                "what the site recorded while cut off did not all arrive, or arrived twice");
        assertEquals(asRecorded(writesOfObservations(site, "")), asRecorded(caughtUp),
                "the cloud's copy of the site's trail is not the site's trail");

        // The tenant's position now names a trail that is not the site's, as
        // it would after the site was rebuilt: the site hands everything again.
        lane.origin().trail().handed("not-the-site's-trail", List.of(), "0");
        site.syncRound();

        assertEquals(before + 3, writesOfObservations(cloud, "site=site").size(),
                "an entry the site handed again was recorded twice");
    }

    @Test
    @Order(7)
    @DisplayName("a place reads no trail: not through the tenant's FHIR door, and not on what the "
            + "tenant replicates to it")
    @Proving(DboPromises.SYNC_A_PLACE_HANDS_ITS_TRAIL_TO_ITS_TENANT)
    void aPlaceReadsNoTrail() throws Exception {
        HttpResponse<String> asked = http.send(HttpRequest.newBuilder(
                        URI.create(base(cloud, CLINIC) + "/fhir/AuditEvent"))
                        .header("Authorization", "Bearer "
                                + clientToken(cloud, CLINIC, "site", "site-secret"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(asked.statusCode() == 401 || asked.statusCode() == 403,
                "a place read its tenant's trail: " + asked.statusCode());

        FeedChunk<FeedItem> offered =
                lane.placeFeed(Place.RECORDS).readFor("site", 500,
                        FeedSelection.ofTypes(
                                java.util.Set.of("AuditEntry")));
        assertTrue(offered.items().stream().noneMatch(item -> "AuditEntry".equals(
                        item.typeName())),
                "a place was offered its tenant's trail on what the tenant replicates");
    }

    @Test
    @Order(8)
    @DisplayName("what a run on the site wrote is held by its tenant within a sync round, filed "
            + "under the site, while what the site wrote outside any run stays on the site")
    @Proving(DboPromises.SYNC_A_PLACE_HANDS_ITS_WORK_TO_ITS_TENANT)
    void whatASitesRunWroteReachesItsTenant() throws Exception {
        performedOnTheSite("hba1c-on-the-site");
        assertEquals(201, post(site, CLINIC, "Observation", """
                {"resourceType":"Observation","status":"final","code":{"text":"kept-on-the-site"}}"""));
        site.syncRound();

        String atTheTenant = read(cloud, CLINIC, "Observation");
        assertTrue(atTheTenant.contains("hba1c-on-the-site")
                        && atTheTenant.contains("urn:dbo:upstream:site"),
                "what the site's run wrote is not at the tenant, filed under the site: "
                        + atTheTenant);
        assertTrue(!atTheTenant.contains("kept-on-the-site"),
                "what the site wrote outside any run reached the tenant");
        assertTrue(new Runs(cloud.runtime(CLINIC).orElseThrow().engine())
                        .byKey("site" + Lanes.MIRROR_SEPARATOR + RECORD
                                + "/hba1c-on-the-site").isPresent(),
                "the site's run is not mirrored beside the tenant's own");
    }

    @Test
    @Order(9)
    @DisplayName("what a site's runs wrote while it was cut off reaches its tenant once it is "
            + "back, and once")
    @Proving(DboPromises.SYNC_A_PLACE_HANDS_ITS_WORK_TO_ITS_TENANT)
    void whatASiteDidCutOffArrivesOnceItIsBack() throws Exception {
        site.readsItsOriginThrough(CLINIC, null);
        performedOnTheSite("glucose-cut-off");
        site.syncRound();
        assertTrue(!read(cloud, CLINIC, "Observation").contains("glucose-cut-off"),
                "the site handed its work while it was cut off");

        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();
        site.syncRound();
        assertEquals(1, times("glucose-cut-off", read(cloud, CLINIC, "Observation")),
                "what the site did while cut off did not arrive once it was back, or arrived "
                        + "twice");
    }

    @Test
    @Order(10)
    @DisplayName("a site restarted with its origin away comes up from what it holds")
    @Proving(DboPromises.SYNC_A_PLACE_SERVES_WHAT_IT_HOLDS_WHILE_ITS_ORIGIN_IS_AWAY)
    void aPlaceRestartedOfflineServesWhatItHolds() throws Exception {
        site.close();
        site = node(siteDir, siteDatabases);
        site.servesAPlaceOf(CLINIC);

        UntilServed.scan(site, ROOT, CLINIC);

        assertTrue(read(site, CLINIC, "Organization").contains("Elva perearstikeskus"),
                "a site restarted offline did not serve what it held");
        assertEquals(422, post(site, CLINIC, "Observation",
                "{\"resourceType\":\"Observation\",\"status\":\"nonesuch\"}"),
                "a site restarted offline came up without its face");
    }

    @Test
    @Order(12)
    @DisplayName("a step declared to start on the clinic's places starts on the site with its "
            + "origin away, under the site's own system run, and never in the cloud")
    @Proving(DboPromises.PROC_A_STEP_STARTS_WHERE_IT_IS_DECLARED_TO)
    void aSiteStartsItsOwnStepsWithItsOriginAway() throws Exception {
        site.readsItsOriginThrough(CLINIC, null);
        try {
            assertEquals(java.util.Map.of(CALIBRATE, "0 * * * * *"),
                    CLOCKS.get(siteDir).rules.get(CLINIC));
            assertTrue(CLOCKS.get(cloudDir).rules.get(CLINIC) == null,
                    "the cloud was given a step that starts on its places: "
                            + CLOCKS.get(cloudDir).rules);

            java.time.Instant tick = java.time.Instant.now()
                    .truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
            calibrated = tick;
            CLOCKS.get(siteDir).opened.get(CLINIC).due(CALIBRATE, tick);

            site.authority(CLINIC).ensureClient("bench", "bench-secret", List.of("work"));
            HttpResponse<String> steps = http.send(HttpRequest.newBuilder(
                                    URI.create(base(site, CLINIC) + "/steps"))
                            .header("Authorization", "Bearer "
                                    + clientToken(site, CLINIC, "bench", "bench-secret"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, steps.statusCode(), steps.body());
            assertTrue(steps.body().contains("\"lastRun\":\"" + CALIBRATE + "/tick/" + tick
                    + "\""), "the site started nothing with its origin away: " + steps.body());
        } finally {
            site.readsItsOriginThrough(CLINIC, connected());
        }
    }

    /** The clinic's step that starts on its places, every minute. */
    private static final String CALIBRATE = "jaam.lab.calibrate";

    /** The tick the site started its calibration on, with its origin away. */
    private static java.time.Instant calibrated;

    @Test
    @Order(13)
    @DisplayName("a run the site performed is listed at its tenant as any other, with the site "
            + "it was performed at, when it was authored there, and the run it was started "
            + "under filed under the site too")
    @Proving(DboPromises.PROC_A_PLACES_RUN_IS_LISTED_AT_HOME_UNDER_ITS_PLACE)
    void aSitesRunIsListedAtHomeUnderTheSite() throws Exception {
        java.time.Instant handed = java.time.Instant.now();
        site.syncRound();

        String key = "site" + Lanes.MIRROR_SEPARATOR + CALIBRATE + "/tick/" + calibrated;
        List<Ongoing> listed = Asking
                .at(cloud.runtime(CLINIC).orElseThrow().engine()).work().key(key)
                .page(10, null).runs();
        assertEquals(1, listed.size(), "the site's run is not listed at its tenant: " + listed);
        Ongoing run = listed.get(0);
        assertEquals("site", run.place(), run.toString());
        assertEquals("site" + Lanes.MIRROR_SEPARATOR + "dbo.tenant.system/serve/" + CLINIC,
                run.parentKey(), "the run it was started under is not filed under the site: "
                        + run);
        assertTrue(run.authored() != null && run.authored().isBefore(handed),
                "the run says it was authored when it arrived, not when the site authored it: "
                        + run);
    }

    @Test
    @Order(11)
    @DisplayName("what the clinic's stream applies from the county is in the clinic's trail "
            + "under the stream's run")
    @Proving(DboPromises.PROC_MACHINERY_WRITES_UNDER_ITS_RUN)
    void whatAStreamAppliesNamesItsRun() throws Exception {
        com.fasterxml.jackson.databind.JsonNode bundle =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(read(cloud, CLINIC,
                        "AuditEvent?_count=1000&run=dbo.sync.stream/apply/" + COUNTY));
        java.util.List<String> about = new java.util.ArrayList<>();
        for (com.fasterxml.jackson.databind.JsonNode entry : bundle.path("entry")) {
            about.add(entry.path("resource").path("entity").toString());
        }
        assertTrue(about.stream().anyMatch(entity -> entity.contains("Organization/")),
                "the organisations the stream applied are not in the trail under its run: "
                        + about);
    }

    /** A token fetched once and again at half its life, never on every call. */
    private static final class HeldToken implements java.util.function.Supplier<String> {

        private final java.util.function.Supplier<String> fetch;
        private String token;
        private long fetchedAt;

        HeldToken(java.util.function.Supplier<String> fetch) {
            this.fetch = fetch;
        }

        @Override
        public synchronized String get() {
            long now = System.currentTimeMillis();
            if (token == null || now - fetchedAt
                    > TenantAuthority.TOKEN_TTL_SECONDS * 1000 / 2) {
                token = fetch.get();
                fetchedAt = now;
            }
            return token;
        }
    }

    /** Each node's key, kept across its restarts as a deployment keeps it. */
    private static final java.util.Map<Path, byte[]> KEYS = new java.util.HashMap<>();

    private static TenantRuntimeManager node(Path dir, LocalDatabasePerTenantProvisioner databases) {
        byte[] kek = KEYS.computeIfAbsent(dir, ignored -> {
            byte[] fresh = new byte[32];
            new java.security.SecureRandom().nextBytes(fresh);
            return fresh;
        });
        TenantRuntimeManager node = new TenantRuntimeManager(dir, databases, "127.0.0.1", 0,
                null, new TenantRuntimeManager.AuthorityConfig(kek, null))
                .stepScheduler(CLOCKS.computeIfAbsent(dir, ignored -> new HandCrankedScheduler()));
        node.serveRuntimeState(OPS);
        return node;
    }

    /** Each node's clock, turned by hand, kept across its restarts. */
    private static final java.util.Map<Path, HandCrankedScheduler> CLOCKS =
            new java.util.HashMap<>();

    private static final String OBSERVATION = """
            {"resourceType":"Observation","status":"final",
             "code":{"coding":[{"system":"http://loinc.org","code":"8867-4"}]}}""";

    /** The trail's entries for writes of observations on that node's clinic. */
    private static List<com.fasterxml.jackson.databind.JsonNode> writesOfObservations(
            TenantRuntimeManager node, String query) throws Exception {
        List<com.fasterxml.jackson.databind.JsonNode> found = new java.util.ArrayList<>();
        com.fasterxml.jackson.databind.JsonNode bundle =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(read(node, CLINIC,
                        "AuditEvent?_count=1000" + (query.isEmpty() ? "" : "&" + query)));
        for (com.fasterxml.jackson.databind.JsonNode entry : bundle.path("entry")) {
            com.fasterxml.jackson.databind.JsonNode event = entry.path("resource");
            if (event.toString().contains("Observation/") && "C".equals(
                    event.path("action").asText())) {
                found.add(event);
            }
        }
        return found;
    }

    /** Each entry as it was recorded: when, by whom, about what. */
    private static java.util.Set<String> asRecorded(
            List<com.fasterxml.jackson.databind.JsonNode> events) {
        java.util.Set<String> said = new java.util.TreeSet<>();
        for (com.fasterxml.jackson.databind.JsonNode event : events) {
            said.add(event.path("recorded").asText() + " "
                    + event.path("agent").path(0).path("who").path("identifier").path("value")
                            .asText() + " " + event.path("entity").toString());
        }
        return said;
    }

    private static TenantRuntimeManager.OriginFeeds connected() {
        return new TenantRuntimeManager.OriginFeeds(lane.placeFeed(Place.RECORDS),
                lane.placeFeed(Place.DEFINITIONS), lane.definitionsWithoutTheFace(),
                lane.origin().trail(), lane.origin().work(), lane.origin().authorisation());
    }

    /**
     * A run of the site's own step, performed on the site: it takes a
     * specimen and its result writes the observation it found.
     */
    private static void performedOnTheSite(String found) {
        performedOnTheSite(found, Outcome.Write.create("""
                {"resourceType":"Observation","status":"final","code":{"text":"%s"}}"""
                .formatted(found)));
    }

    /** The same run, its result the writes given. */
    private static void performedOnTheSite(String found, Outcome.Write... writes) {
        Run ended = attemptedOnTheSite(found, writes);
        assertEquals(null, ended.refused(), "the site refused its own result: " + ended);
    }

    /** The same run, its result the writes given, ended however the site ended it. */
    private static Run attemptedOnTheSite(String found, Outcome.Write... writes) {
        StepDeclaration declared =
                StepDeclaration.of(RECORD, "1", "r4")
                        .taking("specimen", "Observation");
        Runs runs = new Runs(
                site.runtime(CLINIC).orElseThrow().engine());
        Run run = runs.filling(declared,
                RunKind.PIPELINE, found,
                java.util.Map.of("specimen", RunSlot.given(
                        "{\"resourceType\":\"Observation\",\"status\":\"registered\","
                                + "\"code\":{\"text\":\"specimen\"}}")));
        Executor analyser = new Executor("analyser", "1", "example.site", Scope.BASELINE);
        Lane analysing =
                site.fleetLane(CLINIC, RECORD, analyser).orElseThrow();
        analysing.declare(new Declarations.Declared("jaam.lab", "record",
                analyser.name(), analyser.version(), analyser.provider(), analyser.scope(),
                analyser.name()));
        Run held = analysing.claim(run, java.time.Duration.ofMinutes(5))
                .orElseThrow();
        return analysing.committed(held, null, List.of(writes));
    }

    @Test
    @Order(14)
    @DisplayName("a part a run on the site started there reads at the tenant as that run's part, "
            + "both filed under the site")
    @Proving(DboPromises.PROC_A_RUN_IS_STARTED_AS_A_PART_OF_ANOTHER)
    void aSitesTreeReadsTheSameAtHome() throws Exception {
        StepDeclaration declared = StepDeclaration.of(RECORD, "1", "r4")
                .taking("specimen", "Observation");
        Runs runs = new Runs(site.runtime(CLINIC).orElseThrow().engine());
        String specimen = "{\"resourceType\":\"Observation\",\"status\":\"registered\","
                + "\"code\":{\"text\":\"specimen\"}}";
        Run run = runs.filling(declared, RunKind.PIPELINE, "with-a-part",
                java.util.Map.of("specimen", RunSlot.given(specimen)));
        Executor analyser = new Executor("analyser", "1", "example.site", Scope.BASELINE);
        Lane analysing = site.fleetLane(CLINIC, RECORD, analyser).orElseThrow();
        analysing.declare(new Declarations.Declared("jaam.lab", "record",
                analyser.name(), analyser.version(), analyser.provider(), analyser.scope(),
                analyser.name()));
        Run held = analysing.claim(run, java.time.Duration.ofMinutes(5)).orElseThrow();
        Run ended = analysing.committed(held, null, List.of(Outcome.Write.create(
                        "{\"resourceType\":\"Observation\",\"status\":\"final\","
                                + "\"code\":{\"text\":\"with-a-part\"}}")),
                List.of(new Outcome.Part(RECORD, java.util.Map.of("specimen",
                        RunInitiator.Slot.object(specimen)),
                        "the-part", null)));
        assertEquals(null, ended.refused(), "the site refused its own result: " + ended);
        site.syncRound();

        Runs home = new Runs(cloud.runtime(CLINIC).orElseThrow().engine());
        Run parentAtHome = home.byKey("site" + Lanes.MIRROR_SEPARATOR + RECORD + "/with-a-part")
                .orElseThrow(() -> new AssertionError("the site's run did not reach its tenant"));
        List<String> parts;
        try (var asked = Asking.at(cloud.runtime(CLINIC).orElseThrow().engine()).work()
                .childrenOf(parentAtHome.id()).stream()) {
            parts = asked.map(Ongoing::key).toList();
        }
        assertEquals(List.of("site" + Lanes.MIRROR_SEPARATOR + RECORD + "/the-part"), parts,
                "the part the site started is not its run's part at the tenant");
    }

    @Test
    @Order(15)
    @DisplayName("work that lasts opened on the site reads the same at its tenant, filed under "
            + "the site, and is moved only where it is")
    @Proving(DboPromises.PROC_WORK_THAT_LASTS_IS_OPENED_FOR_ITS_REQUEST)
    void workThatLastsComesHomeUnderTheSite() throws Exception {
        StepDeclaration ordering = StepDeclaration.of("jaam.lab.order", "1", "r4")
                .taking("order", "Observation");
        Runs onTheSite = new Runs(site.runtime(CLINIC).orElseThrow().engine());
        Run opened = onTheSite.opening(ordering, "order", "Observation/the-order", null, null);
        onTheSite.accepted(opened, "the-bench", "taken on at the site");
        site.syncRound();

        Runs home = new Runs(cloud.runtime(CLINIC).orElseThrow().engine());
        Run atHome = home.byKey("site" + Lanes.MIRROR_SEPARATOR + "jaam.lab.order/Observation/"
                + "the-order").orElseThrow(() -> new AssertionError(
                        "the site's lasting work did not reach its tenant"));
        assertTrue(atHome.lasting(), atHome.toString());
        assertEquals("accepted", atHome.status().wire(), atHome.toString());
        assertEquals("site", atHome.place(), atHome.toString());
        assertTrue(org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                        () -> home.ended(atHome, Status.CANCELLED,
                                "home", "not ours to end")).getMessage() != null,
                "the tenant moved work that lasts on its site");
    }

    @Test
    @Order(15)
    @DisplayName("work that lasts opened on the site as held by a device, named by its "
            + "identifier, is found by that device on the site and at its tenant")
    @Proving(DboPromises.PROC_LASTING_WORK_IS_FOUND_BY_WHO_HOLDS_IT)
    void workADeviceHoldsOnTheSiteIsFoundByTheDeviceAtItsTenant() throws Exception {
        // By its identifier: the device's record has another id on the site than at home.
        String device = "Device?identifier=urn:dbo-test:analyser|" + java.util.UUID.randomUUID();
        String order = site.runtime(CLINIC).orElseThrow().engine().put(PutRequest.create(
                "Observation", OBSERVATION.getBytes(java.nio.charset.StandardCharsets.UTF_8))).id();
        RunInitiator.Started opened = site.runInitiator().ownedBy(device).starting(CLINIC,
                "jaam.lab.order", java.util.Map.of("order",
                        RunInitiator.Slot.reference("Observation/" + order)), null);
        assertEquals(201, opened.status(), opened.body());
        try (var onTheSite = Asking.at(site.runtime(CLINIC).orElseThrow().engine()).work()
                .ownedBy(device).stream()) {
            assertEquals(List.of(opened.key()), onTheSite.map(Ongoing::key).toList(),
                    "the device's work is not found by the device on the site");
        }
        site.syncRound();

        List<String> atHome;
        try (var asked = Asking.at(cloud.runtime(CLINIC).orElseThrow().engine()).work()
                .ownedBy(device).newestMovedFirst().stream()) {
            atHome = asked.map(Ongoing::key).toList();
        }
        assertEquals(List.of("site" + Lanes.MIRROR_SEPARATOR + opened.key()), atHome,
                "the device's work on the site is not found by the device at its tenant");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> site.runInitiator().ownedBy("analyser"),
                "a holder named by no reference was taken");
    }

    @Test
    @Order(15)
    @DisplayName("what was said of work that lasts on the site — taken, a stage reached, ended "
            + "— is listed at its tenant under that work, by whom, when and why, as the site "
            + "recorded it")
    @Proving(DboPromises.SYNC_WHAT_WAS_SAID_OF_A_PLACES_WORK_GOES_HOME_WITH_IT)
    void whatWasSaidOfTheSitesWorkComesHomeWithIt() throws Exception {
        StepDeclaration ordering = StepDeclaration.of("jaam.lab.order", "1", "r4")
                .taking("order", "Observation");
        Runs onTheSite = new Runs(site.runtime(CLINIC).orElseThrow().engine());
        Run opened = onTheSite.opening(ordering, "order", "Observation/the-traced-order", null,
                null);
        Run taken = onTheSite.accepted(opened, "the-analyser", "taken by the analyser");
        Run staged = onTheSite.reached(taken, "loaded", "the-analyser", "rack 3");
        onTheSite.ended(staged, Status.COMPLETED, "the-analyser", "its result came");
        List<Run> saidThere = acts(onTheSite, onTheSite.byKey(opened.key()).orElseThrow());
        site.syncRound();

        Runs home = new Runs(cloud.runtime(CLINIC).orElseThrow().engine());
        Run atHome = home.byKey("site" + Lanes.MIRROR_SEPARATOR + opened.key())
                .orElseThrow(() -> new AssertionError("the site's work did not reach its tenant"));
        List<Run> saidHome = acts(home, atHome);
        assertEquals(said(saidThere), said(saidHome),
                "what was said of the site's work is not at its tenant as the site recorded it");
        assertTrue(said(saidHome).stream().anyMatch(act -> act.contains("the-analyser")
                        && act.contains("rack 3")),
                "the stage, who reached it and why are not at the tenant: " + said(saidHome));
        assertTrue(saidHome.stream().allMatch(act -> "site".equals(act.place())),
                "an act at the tenant does not say the site it was said at: " + saidHome);
    }

    /** The acts said of a run, in the order they were said. */
    private static List<Run> acts(Runs runs, Run of) {
        return runs.items(of).stream().filter(act -> Runs.ACTS.equals(act.process()))
                .sorted(java.util.Comparator.comparing(Run::authored)).toList();
    }

    /** Each act as what it was, who said it, when and why. */
    private static List<String> said(List<Run> acts) {
        return acts.stream().map(act -> act.step() + " by " + act.assignment().claimant() + " at "
                + act.authored() + ": " + act.assignment().note()).toList();
    }

    @Test
    @Order(16)
    @DisplayName("a record the tenant holds, kept by a site's run by what it says, leaves the "
            + "tenant's record as it was, in content and version, and the tenant's trail says "
            + "the site's write stayed on the site")
    @Proving(DboPromises.SYNC_A_SITE_HANDS_HOME_ONLY_WHAT_IS_ITS_OWN)
    void aSitesWriteBackLeavesTheTenantsOwnRecord() throws Exception {
        String bench = theBench();
        assertEquals(201, post(cloud, CLINIC, "Device", """
                {"resourceType":"Device","identifier":[{"system":"%s","value":"analyser-1"}],
                 "manufacturer":"as the clinic set it up",
                 "location":{"reference":"Location?identifier=%s|bench-1"}}"""
                .formatted(ANALYSERS, BENCHES)));
        com.fasterxml.jackson.databind.JsonNode before = only(cloud, "Device?identifier="
                + ANALYSERS + "|analyser-1");
        assertEquals("Location/" + bench, before.path("location").path("reference").asText());

        performedOnTheSite("keeps-the-analyser", Outcome.Write.upsert(
                "Device?identifier=" + ANALYSERS + "|analyser-1", """
                {"resourceType":"Device","identifier":[{"system":"%s","value":"analyser-1"}],
                 "manufacturer":"as the site keeps it",
                 "location":{"reference":"Location?identifier=%s|bench-1"}}"""
                        .formatted(ANALYSERS, BENCHES)));
        site.syncRound();

        com.fasterxml.jackson.databind.JsonNode after = only(cloud, "Device?identifier="
                + ANALYSERS + "|analyser-1");
        assertEquals(before.path("id").asText(), after.path("id").asText(), after.toString());
        assertEquals(before.path("meta").path("versionId").asText(),
                after.path("meta").path("versionId").asText(), after.toString());
        assertEquals("as the clinic set it up", after.path("manufacturer").asText(),
                after.toString());
        assertEquals("Location/" + bench, after.path("location").path("reference").asText(),
                after.toString());
        com.fasterxml.jackson.databind.JsonNode said = writeBack("keeps-the-analyser");
        assertEquals("write-back." + Lanes.Untaken.KEPT_ON_THE_PLACE,
                said.path("type").path("code").asText(), said.toString());
        assertEquals("Device/" + before.path("id").asText(),
                said.path("entity").path(0).path("what").path("reference").asText(),
                "the tenant's trail does not say which of its records the site's write was "
                        + "about: " + said);
    }

    @Test
    @Order(17)
    @DisplayName("a record a site's run made comes home pointing at the tenant's own record "
            + "where it pointed at the site's record of the same thing")
    @Proving(DboPromises.SYNC_A_SITE_HANDS_HOME_ONLY_WHAT_IS_ITS_OWN)
    void aSitesRecordComesHomePointingAtTheTenantsOwn() throws Exception {
        String bench = theBench();
        performedOnTheSite("at-the-bench", Outcome.Write.create("""
                {"resourceType":"Observation","status":"final","code":{"text":"at-the-bench"},
                 "subject":{"reference":"Location?identifier=%s|bench-1"}}"""
                .formatted(BENCHES)));
        site.syncRound();

        com.fasterxml.jackson.databind.JsonNode home = observed("at-the-bench");
        assertEquals("Location/" + bench, home.path("subject").path("reference").asText(),
                home.toString());
    }

    @Test
    @Order(18)
    @DisplayName("a record a site's run made, pointing at a record its tenant does not hold — "
            + "asked by what it says, or by an id only the site minted — is refused at home and "
            + "nothing pointing nowhere is stored; the tenant's trail says the site's write was "
            + "refused")
    @Proving(DboPromises.SYNC_A_SITE_HANDS_HOME_ONLY_WHAT_IS_ITS_OWN)
    void aReferenceTheTenantCannotAnswerIsRefused() throws Exception {
        assertEquals(201, post(site, CLINIC, "Location", """
                {"resourceType":"Location","name":"only on the site",
                 "identifier":[{"system":"%s","value":"bench-on-the-site"}]}"""
                .formatted(BENCHES)));
        performedOnTheSite("pointing-nowhere", Outcome.Write.create("""
                {"resourceType":"Observation","status":"final","code":{"text":"pointing-nowhere"},
                 "subject":{"reference":"Location?identifier=%s|bench-on-the-site"}}"""
                .formatted(BENCHES)));
        site.syncRound();

        assertTrue(!read(cloud, CLINIC, "Observation").contains("pointing-nowhere"),
                "a record pointing at what its tenant does not hold was stored at home");
        com.fasterxml.jackson.databind.JsonNode said = writeBack("pointing-nowhere");
        assertEquals("write-back." + Lanes.Untaken.REFUSED,
                said.path("type").path("code").asText(), said.toString());
        assertTrue(said.path("entity").path(0).path("what").path("reference").asText()
                .startsWith("Observation/"), said.toString());

        // A patient says nothing it is claimed under here, so the site can
        // name it only by the id it minted for it.
        assertEquals(201, post(site, CLINIC, "Patient", """
                {"resourceType":"Patient","gender":"male","name":[{"text":"seen-on-the-site"}]}"""));
        String patient = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(read(site, CLINIC, "Patient?gender=male")).path("entry").path(0)
                .path("resource").path("id").asText();
        performedOnTheSite("pointing-at-an-id", Outcome.Write.create("""
                {"resourceType":"Observation","status":"final","code":{"text":"pointing-at-an-id"},
                 "subject":{"reference":"Patient/%s"}}""".formatted(patient)));
        site.syncRound();

        assertTrue(!read(cloud, CLINIC, "Observation").contains("pointing-at-an-id"),
                "a record pointing at an id only the site minted was stored at home");
        assertEquals("write-back." + Lanes.Untaken.REFUSED, writeBack("pointing-at-an-id")
                .path("type").path("code").asText());
    }

    @Test
    @Order(19)
    @DisplayName("a reference to a record the site holds as its tenant's, by the tenant's own "
            + "id, comes home as it was")
    @Proving(DboPromises.SYNC_A_SITE_HANDS_HOME_ONLY_WHAT_IS_ITS_OWN)
    void aReferenceBothSidesHoldByOneIdStays() throws Exception {
        String county = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(read(site, CLINIC, "Organization")).path("entry").path(0)
                .path("resource").path("id").asText();
        assertTrue(!county.isEmpty(), "the site holds no organisation of the county's");
        performedOnTheSite("by-the-county", Outcome.Write.create("""
                {"resourceType":"Observation","status":"final","code":{"text":"by-the-county"},
                 "performer":[{"reference":"Organization/%s"}]}""".formatted(county)));
        site.syncRound();

        com.fasterxml.jackson.databind.JsonNode home = observed("by-the-county");
        assertEquals("Organization/" + county,
                home.path("performer").path(0).path("reference").asText(), home.toString());
    }

    @Test
    @Order(20)
    @DisplayName("a type the configuration alone writes is refused to a site's run on the site "
            + "itself, so nothing of it is handed home")
    @Proving(DboPromises.SYNC_A_SITE_HANDS_HOME_ONLY_WHAT_IS_ITS_OWN)
    void whatOnlyTheConfigurationWritesIsRefusedOnTheSite() throws Exception {
        Run ended = attemptedOnTheSite("sets-the-clinic-up", Outcome.Write.create("""
                {"resourceType":"Basic","code":{"text":"set-up-on-the-site"}}"""));
        assertTrue(ended.refused() != null, "a site's run wrote what only the configuration "
                + "writes: " + ended);
        site.syncRound();
        assertTrue(!read(cloud, CLINIC, "Basic").contains("set-up-on-the-site"),
                "what only the configuration writes reached the tenant from a site");
    }

    @Test
    @Order(21)
    @DisplayName("what the clinic authorised in the cloud reaches the site and every later "
            + "authorisation with it; the site reads its register as the cloud does, says when "
            + "what it holds was given, and refuses to be authorised itself")
    @Proving(DboPromises.SYNC_A_PLACE_HOLDS_WHAT_ITS_TENANT_AUTHORISED)
    void aPlaceHoldsWhatItsTenantAuthorised() throws Exception {
        java.time.Instant before = java.time.Instant.now();
        HttpResponse<String> given = authorise(cloud, "{\"rows\":[],\"purposes\":[]}");
        assertEquals(200, given.statusCode(), given.body());
        java.time.Instant after = java.time.Instant.now();
        site.syncRound();

        com.fasterxml.jackson.databind.JsonNode atHome = register(cloud);
        com.fasterxml.jackson.databind.JsonNode onTheSite = register(site);
        java.time.Instant held = java.time.Instant.parse(
                onTheSite.path("held").path("authorisedAt").asText(before.minusSeconds(1)
                        .toString()));
        assertTrue(!held.isBefore(before.truncatedTo(java.time.temporal.ChronoUnit.MILLIS))
                        && !held.isAfter(after),
                "the site does not say it holds the authorisation the clinic just gave: "
                        + onTheSite);
        assertTrue(onTheSite.path("held").hasNonNull("heardAt"),
                "the site does not say when it last heard its origin: " + onTheSite);
        assertEquals(atHome.path("rows"), onTheSite.path("rows"),
                "the site reads its register otherwise than the clinic does at home");
        assertEquals(atHome.path("purposes"), onTheSite.path("purposes"),
                "the site reads its purposes otherwise than the clinic does at home");
        assertTrue(atHome.path("held").isMissingNode(),
                "the clinic at home says it holds a copy: " + atHome);

        HttpResponse<String> here = authorise(site, "{\"rows\":[],\"purposes\":[]}");
        assertEquals(409, here.statusCode(), here.body());
        assertTrue(here.body().contains("not_here"), here.body());

        assertEquals(200, authorise(cloud, "{\"rows\":[],\"purposes\":[]}").statusCode());
        site.syncRound();
        assertTrue(java.time.Instant.parse(register(site).path("held").path("authorisedAt")
                        .asText()).isAfter(held),
                "an authorisation given after the first did not reach the site");
    }

    @Test
    @Order(22)
    @DisplayName("the site refuses a step whose row its clinic never authorised, naming what the "
            + "step is for, and keeps a row processed without authorisation on its incidents; "
            + "once the clinic authorises the purpose in the cloud, both stand on the site")
    @Proving(DboPromises.PROC_A_PLACE_REFUSES_WHAT_DOES_NOT_STAND_THERE)
    void aPlaceRefusesWhatDoesNotStandThere() throws Exception {
        // The same deployment on both nodes: what a provider runs for the
        // clinic in the cloud it runs on the site as well.
        Path management = Files.createTempDirectory("dbo-place-management")
                .resolve(OPERATOR + ".json");
        Files.writeString(management, OPERATOR_DECLARATION);
        cloud.manages(management);
        site.manages(management);
        assertEquals(benchDigests(cloud), benchDigests(site),
                "the site's register is not the one its clinic authorises in the cloud");

        RunInitiator.Started refusal = startWithheldOnTheSite();
        assertTrue(!refusal.accepted() && refusal.body().contains(UPKEEP),
                "the site started work under a row its clinic never authorised, or refused "
                        + "it without saying what it was for: " + refusal.status() + " "
                        + refusal.body());
        assertTrue(site.unapprovedProcessing(CLINIC).stream().anyMatch(incident ->
                        BENCH_NAMED.equals(incident.step()) && UPKEEP.equals(incident.purpose())),
                "the site keeps no incident, naming the purpose, for a row processed without "
                        + "authorisation: " + site.unapprovedProcessing(CLINIC));

        HttpResponse<String> given = authorise(cloud,
                "{\"rows\":[],\"purposes\":[\"" + UPKEEP + "\"]}");
        assertEquals(200, given.statusCode(), given.body());
        site.syncRound();

        assertEquals(java.util.Set.of(), benchSteps(site.unapprovedRows(CLINIC)),
                "the clinic authorised the purpose in the cloud and its rows do not stand on "
                        + "the site");
        assertTrue(site.unapprovedProcessing(CLINIC).stream()
                        .noneMatch(incident -> BENCH_NAMED.equals(incident.step())),
                "the incident stands on the site although the purpose was authorised");
        assertEquals(register(cloud).path("purposes"), register(site).path("purposes"),
                "the site reads the purpose otherwise than the clinic does at home");
    }

    @Test
    @Order(23)
    @DisplayName("cut off from the cloud, the site acts on the last authorisation it holds and "
            + "says how old it is; a withdrawal given meanwhile reaches it once it is back")
    @Proving(DboPromises.SYNC_A_PLACE_ACTS_ON_THE_LAST_AUTHORISATION_IT_HOLDS)
    void aPlaceActsOnTheLastAuthorisationItHolds() throws Exception {
        String heard = register(site).path("held").path("heardAt").asText();
        site.readsItsOriginThrough(CLINIC, null);
        assertEquals(200, authorise(cloud, "{\"rows\":[],\"purposes\":[]}").statusCode());
        site.syncRound();

        assertEquals(java.util.Set.of(), benchSteps(site.unapprovedRows(CLINIC)),
                "the site stopped acting on what it holds while it could not hear its origin");
        assertEquals(heard, register(site).path("held").path("heardAt").asText(),
                "the site says it heard its origin while it was cut off");

        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();

        assertEquals(java.util.Set.of(BENCH_WITHHELD, BENCH_NAMED),
                benchSteps(site.unapprovedRows(CLINIC)),
                "the withdrawal given while the site was cut off did not reach it");
        RunInitiator.Started refusal = startWithheldOnTheSite();
        assertTrue(!refusal.accepted() && refusal.body().contains(UPKEEP),
                "the site started work under a withdrawn row: " + refusal.status() + " "
                        + refusal.body());
        assertTrue(java.time.Instant.parse(register(site).path("held").path("heardAt").asText())
                        .isAfter(java.time.Instant.parse(heard)),
                "the site does not say it heard its origin again");
    }

    @Test
    @Order(24)
    @DisplayName("an application beside the site reads what stands of its clinic's register "
            + "in-process and is told when it changes, an authorisation and a withdrawal "
            + "arriving from the cloud alike, and not when nothing changed")
    @Proving(DboPromises.PROC_AN_APPLICATION_AT_A_PLACE_IS_TOLD_WHAT_STANDS)
    void anApplicationAtAPlaceIsToldWhatStands() throws Exception {
        RegisterStanding standing = site.registerStanding(CLINIC);
        assertTrue(!standing.now().permits(UPKEEP)
                        && !standing.now().steps().contains(BENCH_WITHHELD),
                "the site's application reads a purpose withdrawn as standing: "
                        + standing.now());
        List<RegisterStanding.Standing> told =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        AutoCloseable telling = standing.whenChanged(told::add);

        assertEquals(200, authorise(cloud,
                "{\"rows\":[],\"purposes\":[\"" + UPKEEP + "\"]}").statusCode());
        site.syncRound();
        assertEquals(1, told.size(), "the application was not told once of the authorisation "
                + "arriving from the cloud: " + told);
        assertTrue(told.get(0).permits(UPKEEP)
                        && told.get(0).steps().containsAll(List.of(BENCH_WITHHELD, BENCH_NAMED))
                        && told.get(0).heardAt() != null,
                "what the application was told is not what stands: " + told.get(0));

        site.syncRound();
        assertEquals(1, told.size(), "the application was told again with nothing changed");

        assertEquals(200, authorise(cloud, "{\"rows\":[],\"purposes\":[]}").statusCode());
        site.syncRound();
        assertEquals(2, told.size(), "the application was not told of the withdrawal");
        assertEquals(RegisterStanding.State.NOT, told.get(1).purposes().get(UPKEEP),
                String.valueOf(told.get(1)));

        telling.close();
        assertEquals(200, authorise(cloud,
                "{\"rows\":[],\"purposes\":[\"" + UPKEEP + "\"]}").statusCode());
        site.syncRound();
        assertEquals(2, told.size(), "an application that stopped listening was told");
        assertTrue(standing.now().permits(UPKEEP), "reading on the spot did not see the "
                + "authorisation: " + standing.now());
    }

    @Test
    @Order(25)
    @DisplayName("the site keeps an analyser's message under the kind its clinic declares, and "
            + "refuses one put under a kind the clinic does not declare or under none, saying "
            + "which kinds there are")
    @Proving(DboPromises.POL_CONTENT_IS_OF_A_DECLARED_KIND)
    void contentIsPutUnderADeclaredKind() throws Exception {
        HttpResponse<String> kept = putContent(site, "?kind=analyser-message");
        assertEquals(201, kept.statusCode(), kept.body());
        assertTrue(kept.body().contains("\"kind\":\"analyser-message\""), kept.body());

        for (String undeclared : List.of("?kind=nonesuch", "")) {
            HttpResponse<String> refused = putContent(site, undeclared);
            assertEquals(400, refused.statusCode(), undeclared + ": " + refused.body());
            assertTrue(refused.body().contains("analyser-message"),
                    "the refusal does not say which kinds there are: " + refused.body());
        }
    }

    @Test
    @Order(26)
    @DisplayName("the site lets an analyser's message go when a place's window passes, and the "
            + "cloud keeps one as old for the tenant's")
    @Proving(DboPromises.POL_CONTENT_IS_OF_A_DECLARED_KIND)
    void eachPlaceKeepsContentForItsOwnWindow() throws Exception {
        String atTheSite = Extracted.field(putContent(site, "?kind=analyser-message").body(),
                "key");
        String atHome = Extracted.field(putContent(cloud, "?kind=analyser-message").body(),
                "key");
        backdate(siteDatabases.provision(TenantSpec.parse(HANDING_DECLARATION)).dataSource(),
                atTheSite);
        backdate(cloudDatabases.provision(TenantSpec.parse(CLINIC_DECLARATION)).dataSource(),
                atHome);

        site.retentionRound();
        cloud.retentionRound();
        assertEquals(404, readContent(site, atTheSite),
                "the site kept a message three days old past a place's window of one");
        assertEquals(200, readContent(cloud, atHome),
                "the cloud let a message three days old go inside the tenant's window of thirty");
    }

    @Test
    @Order(27)
    @DisplayName("an analyser's message a run on the site put, and one a record that run wrote "
            + "points at, reach the cloud with the run, under the keys the site gave them and "
            + "once; a message put outside any run stays on the site")
    @Proving(DboPromises.SYNC_CONTENT_TRAVELS_HOME_WITH_ITS_RUN)
    void contentGoesHomeWithItsRun() throws Exception {
        String put = "MSH|^~\\&|ANALYSER|put-by-the-run";
        String pointed = "MSH|^~\\&|ANALYSER|pointed-at";
        String left = "MSH|^~\\&|ANALYSER|left-on-the-site";
        Run run = filledOnTheSite("content-goes-home");
        String byTheRun = Extracted.field(putContent(site,
                "?kind=analyser-message&run=" + run.key(), put).body(), "key");
        String pointedAt = Extracted.field(putContent(site, "?kind=analyser-message", pointed)
                .body(), "key");
        String leftHere = Extracted.field(putContent(site, "?kind=analyser-message", left)
                .body(), "key");
        assertEquals(400, putContent(site, "?kind=analyser-message&run=nonesuch/none", put)
                .statusCode(), "content was put under a run the site never performed");

        Run ended = committedOnTheSite(run, Outcome.Write.create("""
                {"resourceType":"Observation","status":"final","code":{"text":"content-goes-home"},
                 "note":[{"text":"the analyser's message: %s/blob/%s"}]}"""
                .formatted(base(site, CLINIC), pointedAt)));
        assertEquals(null, ended.refused(), "the site refused its own result: " + ended);
        site.syncRound();

        assertEquals(put, readContentText(cloud, byTheRun),
                "what the site's run put did not reach the cloud as it was");
        assertEquals(pointed, readContentText(cloud, pointedAt),
                "what the site's record points at did not reach the cloud");
        assertEquals(404, readContent(cloud, leftHere),
                "what the site put outside any run reached the cloud");
        String mirrored = "site" + Lanes.MIRROR_SEPARATOR + run.key();
        assertEquals(List.of(byTheRun, pointedAt).stream().sorted().toList(),
                cloud.runtime(CLINIC).orElseThrow().blobs().keysPutBy(mirrored).stream()
                        .sorted().toList(),
                "the content is not filed under the site's run at the cloud");

        site.syncRound();
        assertEquals(2, cloud.runtime(CLINIC).orElseThrow().blobs().keysPutBy(mirrored).size(),
                "the content arrived again");
    }

    @Test
    @Order(28)
    @DisplayName("an analyser's message a run on the site put while it was cut off reaches the "
            + "cloud once the site is back")
    @Proving(DboPromises.SYNC_CONTENT_TRAVELS_HOME_WITH_ITS_RUN)
    void contentWaitsWhileCutOff() throws Exception {
        site.readsItsOriginThrough(CLINIC, null);
        Run run = filledOnTheSite("content-cut-off");
        String key = Extracted.field(putContent(site,
                "?kind=analyser-message&run=" + run.key(), "MSH|^~\\&|ANALYSER|cut-off")
                .body(), "key");
        assertEquals(null, committedOnTheSite(run, Outcome.Write.create("""
                {"resourceType":"Observation","status":"final","code":{"text":"content-cut-off"}}""")
        ).refused());
        site.syncRound();
        assertEquals(404, readContent(cloud, key), "the site handed content while cut off");

        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();
        site.syncRound();
        assertEquals("MSH|^~\\&|ANALYSER|cut-off", readContentText(cloud, key),
                "content put while cut off did not arrive once the site was back");
    }

    @Test
    @Order(29)
    @DisplayName("a run the site performed behind more of its own housekeeping than a round "
            + "reads reaches its tenant in the next round, with what it wrote")
    @Proving(DboPromises.SYNC_A_PLACE_HANDS_ITS_WORK_TO_ITS_TENANT)
    void aRunBehindHousekeepingReachesItsTenantInARound() throws Exception {
        site.syncRound();
        Runs here = new Runs(site.runtime(CLINIC).orElseThrow().engine());
        // More than a round reads of the feed: fifty stretches of two hundred.
        for (int i = 0; i < 10_050; i++) {
            here.sweep("site.housekeeping", "tidy", "behind-" + i);
        }
        performedOnTheSite("behind-housekeeping");
        site.syncRound();
        assertTrue(new Runs(cloud.runtime(CLINIC).orElseThrow().engine())
                        .byKey("site" + Lanes.MIRROR_SEPARATOR + RECORD
                                + "/behind-housekeeping").isPresent(),
                "a run behind the site's own housekeeping did not reach its tenant in a round");
        assertTrue(read(cloud, CLINIC, "Observation").contains("behind-housekeeping"),
                "what a run behind the site's own housekeeping wrote did not reach its tenant");
    }

    @Test
    @Order(33)
    @DisplayName("a place whose first bring-up failed, and whose declaration gained a step after "
            + "it came up, hands its tenant the runs of that step and of every other, the one "
            + "it held from before the step was declared included, saying until then that "
            + "the run stays with it")
    @Proving({DboPromises.SYNC_A_PLACE_HANDS_ITS_WORK_TO_ITS_TENANT,
            DboPromises.SYNC_A_PLACE_HANDS_THE_WORK_OF_A_STEP_DECLARED_AFTER_IT_CAME_UP,
            DboPromises.SYNC_A_PLACE_SAYS_WHAT_OF_ITS_WORK_STAYS_WITH_IT})
    void aPlaceThatFailedItsFirstBringUpHandsItsWork() throws Exception {
        // The origin gains a step of a process it had none of. Last in the
        // class, because the clinic is rebuilt where it stands.
        Files.writeString(cloudDir.resolve(CLINIC + ".json"), withImaging(CLINIC_DECLARATION));
        declares(cloud, IMAGING);

        PostgreSQLContainer<?> outpostServer = new PostgreSQLContainer<>("postgres:17-alpine");
        outpostServer.start();
        Path outpostDir = Files.createTempDirectory("dbo-place-outpost");
        TenantRuntimeManager outpost = node(outpostDir, new LocalDatabasePerTenantProvisioner(
                outpostServer.getJdbcUrl(), outpostServer.getUsername(),
                outpostServer.getPassword()));
        try {
            Files.writeString(outpostDir.resolve(ROOT + ".json"), ROOT_DECLARATION);
            UntilServed.scan(outpost, ROOT);
            // Applied before the node is told the clinic is a place, as a
            // declaration read before the link is up is: an ordinary tenant
            // handing its orders to a provider this node does not have.
            Files.writeString(outpostDir.resolve(CLINIC + ".json"), HANDING_DECLARATION);
            outpost.scanOnce();
            assertEquals(TenantState.State.FAILED, stateOf(outpost, CLINIC),
                    "the outpost's first bring-up did not fail: " + outpost.troubles());

            cloud.authority(CLINIC).ensureClient("outpost", "outpost-secret", List.of("place"));
            HttpLane toTheCloud = HttpLane.to(URI.create(base(cloud, CLINIC) + "/work"),
                    new HeldToken(() -> clientToken(cloud, CLINIC, "outpost", "outpost-secret")),
                    CLINIC, "outpost",
                    new Executor("outpost", "1", "example.site", Scope.BASELINE));
            outpost.servesAPlaceOf(CLINIC);
            outpost.readsItsOriginThrough(CLINIC, new TenantRuntimeManager.OriginFeeds(
                    toTheCloud.placeFeed(Place.RECORDS), toTheCloud.placeFeed(Place.DEFINITIONS),
                    toTheCloud.definitionsWithoutTheFace(), toTheCloud.origin().trail(),
                    toTheCloud.origin().work(), toTheCloud.origin().authorisation()));
            UntilServed.scan(outpost, CLINIC);

            // A run of the process before the outpost declares it, which its
            // position home passes over.
            filledAt(outpost, IMAGING, "image", "filled-before-it-was-declared");
            outpost.syncRound();
            Runs home = new Runs(cloud.runtime(CLINIC).orElseThrow().engine());
            String before = "outpost" + Lanes.MIRROR_SEPARATOR + IMAGING
                    + "/filled-before-it-was-declared";
            assertTrue(home.byKey(before).isEmpty(),
                    "the outpost handed a run of a process it did not declare");
            String kept = outpost.workKeptAtPlaces().getOrDefault(CLINIC, "");
            assertTrue(kept.contains("jaam.imaging") && !kept.contains("dbo."),
                    "the outpost did not say the run stays with it, or named its own "
                            + "housekeeping beside it: " + kept);

            // And the declaration it serves catches up with its origin's.
            Files.writeString(outpostDir.resolve(CLINIC + ".json"),
                    withImaging(HANDING_DECLARATION));
            declares(outpost, IMAGING);

            performedAt(outpost, IMAGING, "image", "read-at-the-outpost");
            performedAt(outpost, RECORD, "specimen", "recorded-at-the-outpost");
            outpost.syncRound();

            assertTrue(home.byKey(before).isPresent(), "the run the outpost held from before "
                    + "it declared the step was passed over for good");
            assertFalse(outpost.workKeptAtPlaces().containsKey(CLINIC),
                    "the outpost still says work stays with it once it went: "
                            + outpost.workKeptAtPlaces());
            String atTheTenant = read(cloud, CLINIC, "Observation");
            assertTrue(home.byKey("outpost" + Lanes.MIRROR_SEPARATOR + IMAGING
                            + "/read-at-the-outpost").isPresent()
                            && atTheTenant.contains("read-at-the-outpost"),
                    "the run of the step the outpost was declared after it came up, or what "
                            + "it wrote, did not reach its tenant");
            assertTrue(home.byKey("outpost" + Lanes.MIRROR_SEPARATOR + RECORD
                            + "/recorded-at-the-outpost").isPresent()
                            && atTheTenant.contains("recorded-at-the-outpost"),
                    "the run of a step the outpost was declared from the start, or what it "
                            + "wrote, did not reach its tenant");
        } finally {
            outpost.close();
            outpostServer.stop();
        }
    }

    @Test
    @Order(30)
    @DisplayName("with its tenant away a place's retention keeps what its tenant does not hold, "
            + "however old, and says how much and since when; once its tenant holds it, it goes")
    @Proving(DboPromises.SYNC_A_PLACE_NEVER_LOSES_THROUGH_RETENTION_WHAT_ITS_TENANT_DOES_NOT_HOLD)
    void aPlaceKeepsWhatItsTenantDoesNotHold() throws Exception {
        long before = heldHereAlone(site);
        site.readsItsOriginThrough(CLINIC, null);
        performedOnTheSite("specimen-cut-off", held("Specimen", "specimen-cut-off"));
        Thread.sleep(2_100);
        site.retentionRound(CLINIC);

        String cutOff = only(site, "Specimen?identifier=" + SPECIMENS + "|specimen-cut-off")
                .path("id").asText();
        long alone = heldHereAlone(site);
        assertTrue(alone > before, "the node does not say the place holds more alone now: "
                + before + " then " + alone);
        Reading.TenantReading operator = new FleetReader(
                List.of(new Node("site-node", URI.create("http://127.0.0.1:" + site.port()), OPS)),
                Credentials.none(), java.time.Duration.ofSeconds(5)).read(FleetReader.RunFilter.ANY)
                .nodes().get(0).tenants().stream()
                .filter(tenant -> tenant.tenant().equals(CLINIC)).findFirst().orElseThrow();
        assertTrue(((Number) operator.heldHereAlone().get("versions")).longValue() >= alone
                        && !String.valueOf(operator.heldHereAlone().get("oldestAge")).isEmpty(),
                "the operator does not read what the place holds alone, or since when: "
                        + operator.heldHereAlone());

        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();
        assertEquals(1, found(cloud, "Specimen?identifier=" + SPECIMENS + "|specimen-cut-off"),
                "the specimen did not reach the tenant once the place was back");
        site.retentionRound(CLINIC);

        assertEquals(0, found(site, "Specimen?identifier=" + SPECIMENS + "|specimen-cut-off"),
                "the place kept past its bound what its tenant holds now");
        assertTrue(heldHereAlone(site) < alone,
                "the node still counts as held alone what its tenant took");
        site.syncRound();
        boolean audited = false;
        for (com.fasterxml.jackson.databind.JsonNode entry : new com.fasterxml.jackson.databind
                .ObjectMapper().readTree(read(cloud, CLINIC, "AuditEvent?_count=1000&site=site"))
                .path("entry")) {
            com.fasterxml.jackson.databind.JsonNode event = entry.path("resource");
            audited |= "D".equals(event.path("action").asText())
                    && event.path("entity").toString().contains("Specimen/" + cutOff);
        }
        assertTrue(audited, "the place's removal is not in its trail as retention's are");
    }

    @Test
    @Order(31)
    @DisplayName("a record changed on a place since its tenant took it stays, past its bound, "
            + "until the change is held too")
    @Proving(DboPromises.SYNC_A_PLACE_NEVER_LOSES_THROUGH_RETENTION_WHAT_ITS_TENANT_DOES_NOT_HOLD)
    void aChangeSinceTheMarkWaitsForItsOwn() throws Exception {
        site.readsItsOriginThrough(CLINIC, connected());
        performedOnTheSite("specimen-changed", held("Specimen", "specimen-changed"));
        site.syncRound();
        com.fasterxml.jackson.databind.JsonNode taken = only(site,
                "Specimen?identifier=" + SPECIMENS + "|specimen-changed");
        // Changed on the place outside any run: a version its tenant never sees.
        HttpResponse<String> changed = http.send(HttpRequest.newBuilder(URI.create(
                        base(site, CLINIC) + "/fhir/Specimen/" + taken.path("id").asText()))
                        .header("Authorization", "Bearer " + writer(site, CLINIC))
                        .header("Content-Type", "application/fhir+json")
                        .PUT(HttpRequest.BodyPublishers.ofString(
                                ((com.fasterxml.jackson.databind.node.ObjectNode) taken)
                                        .put("status", "unsatisfactory").toString())).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, changed.statusCode(), changed.body());
        Thread.sleep(2_100);
        site.retentionRound(CLINIC);

        assertEquals(1, found(site, "Specimen?identifier=" + SPECIMENS + "|specimen-changed"),
                "the place let go of a record whose latest version its tenant does not hold");
    }

    @Test
    @Order(32)
    @DisplayName("a place lets go of what its tenant holds as long after it was marked as its "
            + "declaration says, its ten-year floor kept by the tenant holding it, and of what "
            + "an application marks; the tenant keeps its floor")
    @Proving({DboPromises.SYNC_A_PLACE_LETS_GO_OF_WHAT_IS_HELD_ELSEWHERE_AS_ITS_DECLARATION_SAYS,
            DboPromises.SYNC_ON_A_PLACE_A_FLOOR_IS_MET_BY_THE_RECORD_HELD_ELSEWHERE})
    void aPlaceLetsGoOfWhatIsHeldElsewhere() throws Exception {
        site.readsItsOriginThrough(CLINIC, connected());
        // Whatever the place has yet to hand goes first, so the round that
        // marks what follows ends well inside the bound it is measured by.
        site.syncRound();
        performedOnTheSite("media-handed-home", held("Media", "media-handed-home"));
        assertEquals(201, post(site, CLINIC, "Media", media("media-marked")));
        assertEquals(201, post(site, CLINIC, "Media", media("media-on-the-place")));
        site.syncRound();
        site.retentionRound(CLINIC);
        assertEquals(1, found(site, "Media?identifier=" + SPECIMENS + "|media-handed-home"),
                "the place let go of it before the declared time after its tenant took it");

        // An application that knows the record is held elsewhere says so.
        com.fasterxml.jackson.databind.JsonNode marked = only(site,
                "Media?identifier=" + SPECIMENS + "|media-marked");
        assertEquals(1, site.runtime(CLINIC).orElseThrow().engine().markHeldElsewhere(List.of(
                new cloud.jengu.dbo.core.api.HeldElsewhere("Media", marked.path("id").asText(),
                        marked.path("meta").path("versionId").asLong(), "the-archive"))),
                "the store did not take the application's mark");
        Thread.sleep(5_100);
        site.retentionRound(CLINIC);

        assertEquals(0, found(site, "Media?identifier=" + SPECIMENS + "|media-handed-home"),
                "the place kept what its tenant holds past the declared time");
        assertEquals(1, found(cloud, "Media?identifier=" + SPECIMENS + "|media-handed-home"),
                "and its tenant does not hold it any more");
        assertEquals(0, found(site, "Media?identifier=" + SPECIMENS + "|media-marked"),
                "the place kept what an application marked as held elsewhere");
        assertEquals(1, found(site, "Media?identifier=" + SPECIMENS + "|media-on-the-place"),
                "the place let go of what nobody marked");
        String trail = site.runtime(CLINIC).orElseThrow().engine()
                .select(Criteria.of("AuditEntry").eq("targetId",
                        EnvelopeValue.of(marked.path("id").asText())))
                .stream()
                .map(entry -> new String(entry.payload(), java.nio.charset.StandardCharsets.UTF_8))
                .filter(entry -> entry.contains("retention-remove")
                        && entry.contains(marked.path("id").asText()))
                .reduce("", String::concat);
        assertTrue(trail.contains("keepAtLeast=PT87600H met elsewhere"),
                "the removal does not say the floor was met elsewhere: " + trail);

        // The tenant holding it keeps the floor, marked or not.
        com.fasterxml.jackson.databind.JsonNode home = only(cloud,
                "Media?identifier=" + SPECIMENS + "|media-handed-home");
        assertEquals(1, cloud.runtime(CLINIC).orElseThrow().engine().markHeldElsewhere(List.of(
                new cloud.jengu.dbo.core.api.HeldElsewhere("Media", home.path("id").asText(),
                        home.path("meta").path("versionId").asLong(), "the-archive"))));
        Thread.sleep(5_100);
        cloud.retentionRound(CLINIC);
        assertEquals(1, found(cloud, "Media?identifier=" + SPECIMENS + "|media-handed-home"),
                "the tenant let go of a record within its floor for being held elsewhere");
    }

    @Test
    @Order(34)
    @DisplayName("a place that began marking after it had handed work home asks its tenant once "
            + "what it holds of it and marks that, and counts as held alone only what its "
            + "declaration bounds")
    @Proving({DboPromises.SYNC_A_PLACE_THAT_MARKED_LATE_MARKS_WHAT_ITS_TENANT_ALREADY_HOLDS,
            DboPromises.SYNC_WHAT_A_PLACE_HOLDS_ALONE_IS_THE_WORK_ITS_TENANT_DOES_NOT_HOLD})
    void aPlaceThatMarkedLateAsksOnce() throws Exception {
        site.readsItsOriginThrough(CLINIC, connected());
        performedOnTheSite("specimen-before-marking",
                held("Specimen", "specimen-before-marking"));
        assertEquals(201, post(site, CLINIC, "Specimen", """
                {"resourceType":"Specimen","status":"available",
                 "identifier":[{"system":"%s","value":"specimen-only-on-the-place"}]}"""
                .formatted(SPECIMENS)));
        site.syncRound();
        assertEquals(1, found(cloud, "Specimen?identifier=" + SPECIMENS
                + "|specimen-before-marking"), "the specimen did not reach the tenant");
        // The place as a release before marking left it: what its tenant took
        // unmarked, and a lane that never asked.
        javax.sql.DataSource place = siteDatabases.provision(TenantSpec.parse(HANDING_DECLARATION))
                .dataSource();
        unmarked(place, null);
        site.runtime(CLINIC).orElseThrow().replication().askedHeld("home", null);
        long before = heldHereAlone(site);

        site.syncRound();
        long after = heldHereAlone(site);
        assertTrue(after < before, "the place still counts as held alone what its tenant holds: "
                + before + " then " + after);
        assertTrue(heldHereAloneRow(site).path("unbounded").asLong() > 0,
                "the node does not say apart what no declaration bounds");
        Thread.sleep(2_100);
        site.retentionRound(CLINIC);
        assertEquals(0, found(site, "Specimen?identifier=" + SPECIMENS
                + "|specimen-before-marking"), "the place kept past its bound what its tenant "
                + "held from before it marked");
        assertEquals(1, found(cloud, "Specimen?identifier=" + SPECIMENS
                + "|specimen-before-marking"), "and its tenant does not hold it any more");
        assertEquals(1, found(site, "Specimen?identifier=" + SPECIMENS
                + "|specimen-only-on-the-place"), "the place let go of what its tenant never held");

        // Asked once: rewired, the place does not ask again, so a mark lost
        // since stays lost.
        performedOnTheSite("specimen-after-asking", held("Specimen", "specimen-after-asking"));
        site.syncRound();
        unmarked(place, only(site, "Specimen?identifier=" + SPECIMENS + "|specimen-after-asking")
                .path("id").asText());
        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();
        Thread.sleep(2_100);
        site.retentionRound(CLINIC);
        assertEquals(1, found(site, "Specimen?identifier=" + SPECIMENS
                + "|specimen-after-asking"), "the place asked its tenant again after it had asked "
                + "of everything from before");
    }

    /** Takes away the place's marks: of one record, or of all with null. */
    private static void unmarked(javax.sql.DataSource place, String id) throws Exception {
        try (java.sql.Connection c = place.getConnection();
             java.sql.PreparedStatement ps = c.prepareStatement(
                     "DELETE FROM state.r4_held_elsewhere WHERE ?::uuid IS NULL "
                             + "OR object_id = ?::uuid")) {
            ps.setString(1, id);
            ps.setString(2, id);
            assertTrue(ps.executeUpdate() > 0, "no mark to take away");
        }
    }

    @Test
    @Order(35)
    @DisplayName("records whose identity is internal go home by their id alone, labels shared "
            + "or not; what the tenant declined of them before goes home once; and the place "
            + "says what its tenant still declines, how many, of which types and since when")
    @Proving({DboPromises.SYNC_A_RECORD_WHOSE_IDENTITY_IS_INTERNAL_IS_KNOWN_BY_ITS_ID_ALONE,
            DboPromises.SYNC_A_PLACE_HEARS_WHAT_ITS_TENANT_DID_NOT_TAKE})
    void anInternalRecordIsKnownByItsIdAlone() throws Exception {
        site.readsItsOriginThrough(CLINIC, connected());
        // Two records of one run sharing a label, as an analyser's pair does.
        performedOnTheSite("a-labelled-pair", labelled("pair", "first of the pair"),
                labelled("pair", "second of the pair"));
        site.syncRound();
        assertEquals(2, found(cloud, "Observation?identifier=" + LABELS + "|pair"),
                "the tenant took one of two records sharing a label as the other");

        // What a release before this one declined by its label: on the place
        // alone, and on the tenant's trail as kept on the place.
        String before = declinedBefore("declined-before");
        site.runtime(CLINIC).orElseThrow().replication().handedAgain("home", null);
        site.syncRound();
        assertEquals(before, only(cloud, "Observation?identifier=" + LABELS + "|declined-before")
                .path("id").asText(), "what the tenant declined before did not go home once");
        // Handed again once: rewired, the place does not hand again what its
        // tenant's trail says since.
        declinedBefore("declined-after");
        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();
        assertEquals(0, found(cloud, "Observation?identifier=" + LABELS + "|declined-after"),
                "the place handed again what its tenant declined after it had handed all of it");

        // A record the tenant holds one of its own of, by what it says, it
        // still declines, and the place says so.
        assertEquals(201, post(cloud, CLINIC, "Device", """
                {"resourceType":"Device","identifier":[{"system":"%s","value":"analyser-2"}],
                 "manufacturer":"as the clinic set it up"}""".formatted(ANALYSERS)));
        long declined = heldHereAloneRow(site).path("declined").path("records").asLong();
        performedOnTheSite("keeps-another-analyser", Outcome.Write.upsert(
                "Device?identifier=" + ANALYSERS + "|analyser-2", """
                {"resourceType":"Device","identifier":[{"system":"%s","value":"analyser-2"}],
                 "manufacturer":"as the site keeps it"}""".formatted(ANALYSERS)));
        site.syncRound();
        com.fasterxml.jackson.databind.JsonNode said = heldHereAloneRow(site).path("declined");
        assertEquals(declined + 1, said.path("records").asLong(),
                "the place does not say its tenant declined its record: " + said);
        assertTrue(said.path("types").has("Device") && !said.path("since").asText().isEmpty(),
                "the place does not say of which types, or since when: " + said);
        assertTrue(site.workKeptAtPlaces().getOrDefault(CLINIC, "").contains("Device"),
                "the node's account does not say the tenant declined the place's records: "
                        + site.workKeptAtPlaces());
    }

    @Test
    @Order(35)
    @DisplayName("what the tenant declined of a place's records, holding its own in their place, "
            + "is not said to wait on the tenant: the place says it apart and lets it go as held "
            + "there, once its type's time held elsewhere has passed")
    @Proving(DboPromises.SYNC_A_PLACE_LETS_GO_OF_WHAT_ITS_TENANT_DECLINED)
    void whatTheTenantDeclinedIsSaidApartAndLetGo() throws Exception {
        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();
        String panel = """
                {"resourceType":"Group","type":"device","actual":true,
                 "identifier":[{"system":"urn:dbo-test:panel","value":"panel-declined"}],
                 "name":"%s"}""";
        assertEquals(201, post(cloud, CLINIC, "Group", panel.formatted("as the clinic keeps it")));
        long aloneBefore = site.placeHoldings(CLINIC).orElseThrow().now().alone().versions();
        performedOnTheSite("keeps-another-panel", Outcome.Write.upsert(
                "Group?identifier=urn:dbo-test:panel|panel-declined",
                panel.formatted("as the site keeps it")));
        site.syncRound();

        cloud.jengu.dbo.tenant.api.PlaceHoldings.Holdings now =
                site.placeHoldings(CLINIC).orElseThrow().now();
        assertTrue(now.declined().versions() >= 1,
                "the place does not say what its tenant declined: " + now);
        assertTrue(now.aloneByType().get("Group") == null,
                "what the tenant declined is said to wait on it: " + now.aloneByType());
        assertEquals(aloneBefore, now.alone().versions(),
                "what the place holds alone grew by what its tenant declined: " + now);

        Thread.sleep(5_100);
        site.retentionRound(CLINIC);
        assertEquals(0, found(site, "Group?identifier=urn:dbo-test:panel|panel-declined"),
                "the place kept for good what its tenant declined, past its type's time");
        assertTrue(site.placeHoldings(CLINIC).orElseThrow().now().declined().versions()
                        < now.declined().versions(),
                "what retention let go of is still said to be declined");
    }

    /** The step a person at the tenant starts over what the site recorded, and the site performs. */
    private static final String DECIDE = "jaam.lab.decide";

    @Test
    @Order(36)
    @DisplayName("work a person at the tenant starts over what the site recorded and let go of "
            + "is performed on the site, bringing the record, which the site keeps while the "
            + "work is open and lets go of once it ends; a run naming what neither holds fails "
            + "saying which, on the site and at the tenant")
    @Proving({DboPromises.SYNC_WORK_A_TENANT_HANDS_A_PLACE_BRINGS_WHAT_IT_NAMES,
            DboPromises.SYNC_A_PLACE_DOES_NOT_LET_GO_OF_WHAT_ITS_OPEN_WORK_NAMES,
            DboPromises.SYNC_A_RUN_HANDED_TO_A_PLACE_NEVER_WAITS_SILENTLY_FOR_AN_INPUT})
    void workATenantHandsAPlaceBringsWhatItNames() throws Exception {
        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();
        String query = "Media?identifier=" + SPECIMENS + "|media-decided-later";
        performedOnTheSite("media-decided-later", held("Media", "media-decided-later"));
        site.syncRound();
        Thread.sleep(5_100);
        site.retentionRound(CLINIC);
        assertEquals(0, found(site, query),
                "the site kept what its tenant holds past the declared time");
        String media = only(cloud, query).path("id").asText();

        cloud.authority(CLINIC).ensureClient("decider", "decider-secret", List.of("work"));
        String decider = clientToken(cloud, CLINIC, "decider", "decider-secret");
        HttpResponse<String> started = decide("Media/" + media, "", decider);
        assertEquals(201, started.statusCode(), started.body());
        String key = keyOf(started.body());
        Runs atTheTenant = new Runs(cloud.runtime(CLINIC).orElseThrow().engine());
        assertEquals("site", atTheTenant.byKey(key).orElseThrow().addressee().place(),
                "the tenant did not address work over the site's record to the site");

        site.syncRound();
        assertEquals(1, found(site, query),
                "the work did not bring the record the site had let go of");
        Runs onTheSite = new Runs(site.runtime(CLINIC).orElseThrow().engine());
        Run arrived = onTheSite.byKey(key).orElseThrow(() -> new AssertionError(
                "the site did not take the work its tenant addressed to it"));
        assertEquals(Status.READY, arrived.status(), arrived.toString());

        // Held elsewhere and past the bound, and still kept: the work is open.
        com.fasterxml.jackson.databind.JsonNode brought = only(site, query);
        site.runtime(CLINIC).orElseThrow().engine().markHeldElsewhere(List.of(
                new cloud.jengu.dbo.core.api.HeldElsewhere("Media", media,
                        brought.path("meta").path("versionId").asLong(), "home")));
        Thread.sleep(5_100);
        site.retentionRound(CLINIC);
        assertEquals(1, found(site, query),
                "the site let go of a record its open work names");

        Executor deciding = new Executor("decider", "1", "example.site", Scope.BASELINE);
        Lane lane = site.fleetLane(CLINIC, DECIDE, deciding).orElseThrow();
        lane.declare(new Declarations.Declared("jaam.lab", "decide", deciding.name(),
                deciding.version(), deciding.provider(), deciding.scope(), deciding.name()));
        Run claimed = lane.claim(arrived, java.time.Duration.ofMinutes(5)).orElseThrow(() ->
                new AssertionError("the site's runner could not take the work handed to it"));
        assertEquals(1, lane.inputs(claimed).getOrDefault("result", List.of()).size(),
                "the work handed to the site does not reach the record it names there");
        lane.committed(claimed, null, List.of());

        site.syncRound();
        Run ended = atTheTenant.byKey(key).orElseThrow();
        assertEquals(Status.COMPLETED, ended.status(),
                "the site's ending did not end the tenant's run: " + ended);
        assertEquals("site", ended.addressee().place(),
                "the tenant's run no longer says which place performed it");
        assertEquals(0, found(site, query),
                "the site kept what the work brought after the work ended");
        assertEquals(1, found(cloud, query), "and its tenant still holds it");

        // Named and never held anywhere: said, not waited on.
        HttpResponse<String> nowhere = decide("Media/" + java.util.UUID.randomUUID(),
                ",\"for\":{\"place\":\"site\"}", decider);
        assertEquals(201, nowhere.statusCode(), nowhere.body());
        String unheld = keyOf(nowhere.body());
        site.syncRound();
        Run failed = onTheSite.byKey(unheld).orElseThrow(() -> new AssertionError(
                "the site did not take the work its tenant addressed to it by name"));
        assertEquals(Status.FAILED, failed.status(), failed.toString());
        assertTrue(String.valueOf(failed.statusReason()).contains("result: Media/"),
                "the failure does not say which input: " + failed.statusReason());
        site.syncRound();
        Run told = atTheTenant.byKey(unheld).orElseThrow();
        assertEquals(Status.FAILED, told.status(),
                "the tenant's run does not say the site could not perform it: " + told);
        assertEquals(failed.statusReason(), told.statusReason());
    }

    @Test
    @Order(37)
    @DisplayName("work a person at the tenant starts in a role over what the site recorded is "
            + "offered to the site's runners, held by nobody at the tenant meanwhile, and ends "
            + "at the tenant as asked for by that person; an application names the place, and "
            + "work somebody at the tenant holds as it arrives fails on the site saying who")
    @Proving({DboPromises.SYNC_WORK_A_PERSON_STARTS_THAT_A_PLACE_PERFORMS_IS_PERFORMED_THERE,
            DboPromises.SYNC_A_RUN_HANDED_TO_A_PLACE_HELD_AT_ITS_TENANT_ENDS_SAYING_SO})
    void workAPersonStartsInARoleIsThePlacesRunnersToPerform() throws Exception {
        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();
        String query = "Media?identifier=" + SPECIMENS + "|media-decided-by-a-person";
        performedOnTheSite("media-decided-by-a-person", held("Media", "media-decided-by-a-person"));
        site.syncRound();
        String media = only(cloud, query).path("id").asText();
        // The site's runner, polling from before the work exists, as one does.
        Executor deciding = new Executor("decider", "1", "example.site", Scope.BASELINE);
        Lane lane = site.fleetLane(CLINIC, DECIDE, deciding).orElseThrow();
        lane.declare(new Declarations.Declared("jaam.lab", "decide", deciding.name(),
                deciding.version(), deciding.provider(), deciding.scope(), deciding.name()));
        lane.poll(java.util.Set.of("decide"), 50);

        cloud.authority(CLINIC).ensureRoleGrant("chemist", List.of("work/jaam.lab.*"));
        var engine = cloud.runtime(CLINIC).orElseThrow().engine();
        String chemist = "Practitioner/" + engine.put(PutRequest.create("Practitioner",
                "{\"resourceType\":\"Practitioner\"}".getBytes(
                        java.nio.charset.StandardCharsets.UTF_8))).id();
        engine.put(PutRequest.create("PractitionerRole", ("{\"resourceType\":"
                + "\"PractitionerRole\",\"active\":true,\"practitioner\":{\"reference\":\""
                + chemist + "\"},\"code\":[{\"coding\":[{\"code\":\"chemist\"}]}]}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        RunInitiator asChemist = cloud.runInitiator().actingFor(chemist, "chemist");
        RunInitiator.Started started = asChemist.starting(CLINIC, DECIDE, java.util.Map.of(
                "result", RunInitiator.Slot.reference("Media/" + media)), null);
        assertEquals(201, started.status(), started.body());
        Runs atTheTenant = new Runs(engine);
        Run asked = atTheTenant.byKey(started.key()).orElseThrow();
        assertEquals("site", asked.addressee().place(), asked.toString());
        assertEquals(null, asked.assignment(),
                "the person who asked holds work the site performs: " + asked);

        site.syncRound();
        List<Run> offered = lane.poll(java.util.Set.of("decide"), 50);
        Run arrived = offered.stream().filter(run -> run.key().equals(started.key()))
                .findFirst().orElseThrow(() -> new AssertionError(
                        "the site's runners were not offered the work its tenant handed it"));
        Run claimed = lane.claim(arrived, java.time.Duration.ofMinutes(5)).orElseThrow(() ->
                new AssertionError("the site's runner could not take the work: " + arrived));
        lane.committed(claimed, null, List.of());
        site.syncRound();
        Run ended = atTheTenant.byKey(started.key()).orElseThrow();
        assertEquals(Status.COMPLETED, ended.status(), ended.toString());
        assertEquals(chemist, ended.requester(), "the work no longer says who asked for it");
        assertEquals("completed", asChemist.answer(CLINIC, started.run()).state(),
                "the person is not answered how the work they asked for ended");

        RunInitiator.Started named = asChemist.starting(CLINIC, DECIDE, java.util.Map.of(
                "result", RunInitiator.Slot.reference("Media/" + media)), null,
                Run.Addressee.place("site"));
        assertEquals(201, named.status(), named.body());
        Run toBeHeld = atTheTenant.byKey(named.key()).orElseThrow();
        assertEquals("site", toBeHeld.addressee().place(),
                "an application could not name the place that performs the work");

        // Taken at the tenant before the site's round: said, not left ready.
        atTheTenant.claimAsPerson(toBeHeld, "PractitionerRole/chemist",
                java.time.Duration.ofMinutes(5), chemist).orElseThrow();
        site.syncRound();
        Run refused = onTheSite(named.key());
        assertEquals(Status.FAILED, refused.status(), refused.toString());
        assertTrue(String.valueOf(refused.statusReason()).contains("held by " + chemist),
                "the site does not say who holds the work: " + refused.statusReason());
        site.syncRound();
        Run told = atTheTenant.byKey(named.key()).orElseThrow();
        assertEquals(Status.FAILED, told.status(),
                "the tenant's run does not say the site could not take it: " + told);
        assertEquals(refused.statusReason(), told.statusReason());
    }

    @Test
    @Order(38)
    @DisplayName("work the site starts itself over what it recorded and let go of brings the "
            + "record back from its tenant, keeps it while the work is open, lets it go when "
            + "the work ends and brings it again for later work; a run naming what neither "
            + "holds fails saying which")
    @Proving({DboPromises.SYNC_WORK_ON_A_PLACE_BRINGS_BACK_WHAT_IT_LET_GO_OF,
            DboPromises.SYNC_A_RUN_ON_A_PLACE_NEVER_WAITS_SILENTLY_FOR_WHAT_IT_LET_GO_OF})
    void workTheSiteStartsItselfBringsBackWhatItLetGoOf() throws Exception {
        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();
        String query = "Media?identifier=" + SPECIMENS + "|media-corrected-later";
        performedOnTheSite("media-corrected-later", held("Media", "media-corrected-later"));
        site.syncRound();
        Thread.sleep(5_100);
        site.retentionRound(CLINIC);
        assertEquals(0, found(site, query),
                "the site kept what its tenant holds past the declared time");
        String media = only(cloud, query).path("id").asText();
        Executor deciding = new Executor("decider", "1", "example.site", Scope.BASELINE);
        Lane lane = site.fleetLane(CLINIC, DECIDE, deciding).orElseThrow();
        lane.declare(new Declarations.Declared("jaam.lab", "decide", deciding.name(),
                deciding.version(), deciding.provider(), deciding.scope(), deciding.name()));

        for (String round : List.of("first", "again")) {
            Run started = decidedOnTheSite("Media/" + media, round);
            site.syncRound();
            assertEquals(1, found(site, query), "the site's own work did not bring back, "
                    + round + ", the record it let go of");
            Run waiting = onTheSite(started.key());
            assertEquals(Status.READY, waiting.status(), waiting.toString());
            Run claimed = lane.claim(waiting, java.time.Duration.ofMinutes(5)).orElseThrow();
            assertEquals(1, lane.inputs(claimed).getOrDefault("result", List.of()).size(),
                    "the site's own work does not reach the record it brought back");
            lane.committed(claimed, null, List.of());
            site.syncRound();
            assertEquals(0, found(site, query),
                    "the site kept what its work brought back after the work ended");
            assertEquals(1, found(cloud, query), "and its tenant still holds it");
        }

        Run nowhere = decidedOnTheSite("Media/" + java.util.UUID.randomUUID(), "nowhere");
        site.syncRound();
        Run failed = onTheSite(nowhere.key());
        assertEquals(Status.FAILED, failed.status(), failed.toString());
        assertTrue(String.valueOf(failed.statusReason()).contains("result: Media/"),
                "the failure does not say which input: " + failed.statusReason());
    }

    /** A decision the site started itself, over a record by reference, and not yet taken. */
    private static Run decidedOnTheSite(String result, String found) {
        return new Runs(site.runtime(CLINIC).orElseThrow().engine()).filling(
                StepDeclaration.of(DECIDE, "1", "r4").taking("result", "Media"),
                RunKind.PIPELINE, "decided-on-the-site-" + found,
                java.util.Map.of("result", RunSlot.referring(result)));
    }

    @Test
    @Order(39)
    @DisplayName("a place says what it holds alone and what it holds that is held elsewhere and "
            + "not yet let go, each as versions and bytes by type and in total, with when the "
            + "soonest of it goes and when retention last and next sweeps, on the node's row, "
            + "to the operator and in-process on the place")
    @Proving(DboPromises.SYNC_A_PLACE_SAYS_WHAT_IT_HOLDS_AS_A_COUNT_AND_A_SIZE_WITH_WHEN_IT_GOES)
    void aPlaceSaysWhatItHoldsAndWhenItGoes() throws Exception {
        // One Media its tenant takes and marks, one Specimen it holds alone.
        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();
        performedOnTheSite("media-read-beside", held("Media", "media-read-beside"));
        site.syncRound();
        java.time.Instant marked = java.time.Instant.now();
        site.readsItsOriginThrough(CLINIC, null);
        performedOnTheSite("specimen-read-beside", held("Specimen", "specimen-read-beside"));
        site.retentionRound(CLINIC);

        com.fasterxml.jackson.databind.JsonNode row = clinicRow(site);
        com.fasterxml.jackson.databind.JsonNode alone = row.path("heldHereAlone");
        com.fasterxml.jackson.databind.JsonNode elsewhere = row.path("heldElsewhereNotYetLetGo");
        assertTrue(alone.path("byType").path("Specimen").path("versions").asLong() >= 1
                        && alone.path("byType").path("Specimen").path("bytes").asLong() > 0
                        && alone.path("bytes").asLong()
                        >= alone.path("byType").path("Specimen").path("bytes").asLong(),
                "the node does not say what the place holds alone by type as a size: " + alone);
        com.fasterxml.jackson.databind.JsonNode media = elsewhere.path("byType").path("Media");
        assertTrue(media.path("versions").asLong() >= 1 && media.path("bytes").asLong() > 0
                        && elsewhere.path("versions").asLong() >= media.path("versions").asLong(),
                "the node does not say what the place holds that is held elsewhere: " + row);
        java.time.Instant goes = java.time.Instant.parse(media.path("goesFrom").asText());
        // Another leg's Media may be marked earlier, so the soonest is no later.
        assertTrue(!goes.isAfter(marked.plusSeconds(5)),
                "the soonest Media goes is later than five seconds after it was marked: " + goes);
        assertTrue(!row.path("retention").path("lastSwept").asText().isEmpty(),
                "the node does not say when retention last swept: " + row.path("retention"));

        Reading.TenantReading operator = new FleetReader(
                List.of(new Node("site-node", URI.create("http://127.0.0.1:" + site.port()), OPS)),
                Credentials.none(), java.time.Duration.ofSeconds(5)).read(FleetReader.RunFilter.ANY)
                .nodes().get(0).tenants().stream()
                .filter(tenant -> tenant.tenant().equals(CLINIC)).findFirst().orElseThrow();
        assertTrue(operator.heldElsewhereNotYetLetGo().get("byType") instanceof java.util.Map<?, ?>
                        && operator.heldHereAlone().containsKey("bytes")
                        && operator.retention().containsKey("lastSwept"),
                "the operator does not read what the place holds beside what it holds alone: "
                        + operator);

        cloud.jengu.dbo.tenant.api.PlaceHoldings.Holdings onThePlace =
                site.placeHoldings(CLINIC).orElseThrow(() -> new AssertionError(
                        "the place's node offers no reading of what it holds")).now();
        assertTrue(onThePlace.elsewhereByType().get("Media").goesFrom().equals(goes)
                        && onThePlace.aloneByType().get("Specimen").bytes() > 0
                        && onThePlace.lastSwept() != null,
                "the place does not read in-process what its node's row says: " + onThePlace);
        assertTrue(cloud.placeHoldings(CLINIC).isEmpty(),
                "the tenant's own node offers a place's reading");

        // Past the bound the next sweep removes it, and the reading says so.
        long before = onThePlace.elsewhereByType().get("Media").versions();
        Thread.sleep(5_100);
        site.retentionRound(CLINIC);
        cloud.jengu.dbo.tenant.api.PlaceHoldings.Part after =
                site.placeHoldings(CLINIC).orElseThrow().now().elsewhereByType().get("Media");
        assertTrue(after == null || after.versions() < before,
                "what the sweep let go of is still read as held: " + after);

        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();
    }

    /** The step a change to a decided result starts on the site, over that result. */
    private static final String RELEASE = "jaam.lab.release";

    @Test
    @Order(40)
    @DisplayName("work the site starts itself over what it let go of runs as if it had kept it: "
            + "a result a decision changed stays for the work its change starts, work asked for "
            + "before its record is back waits saying so and fills once it comes, and a slot "
            + "nothing will fill ends the run failed, on the site and at its tenant")
    @Proving(DboPromises.SYNC_A_RUN_ON_A_PLACE_OVER_WHAT_IT_LET_GO_OF_RUNS_AS_IF_IT_HAD_KEPT_IT)
    void workOverWhatTheSiteLetGoOfRunsAsIfItHadKeptIt() throws Exception {
        site.readsItsOriginThrough(CLINIC, connected());
        site.syncRound();
        String query = "Media?identifier=" + SPECIMENS + "|media-released";
        performedOnTheSite("media-released", Outcome.Write.create(
                media("media-released").replace("\"completed\"", "\"preparation\"")));
        String media = only(site, query).path("id").asText();
        site.syncRound();
        Thread.sleep(5_100);
        site.retentionRound(CLINIC);
        assertEquals(0, found(site, query),
                "the site kept what its tenant holds past the declared time");

        // A person decides at the tenant; the decision, on the site, completes the result,
        // and that change starts the release on the site.
        cloud.authority(CLINIC).ensureClient("decider", "decider-secret", List.of("work"));
        String decider = clientToken(cloud, CLINIC, "decider", "decider-secret");
        HttpResponse<String> started = decide("Media/" + media, "", decider);
        assertEquals(201, started.statusCode(), started.body());
        site.syncRound();
        Executor deciding = new Executor("decider", "1", "example.site", Scope.BASELINE);
        Lane decide = site.fleetLane(CLINIC, DECIDE, deciding).orElseThrow();
        decide.declare(new Declarations.Declared("jaam.lab", "decide", deciding.name(),
                deciding.version(), deciding.provider(), deciding.scope(), deciding.name()));
        Run decided = decide.committed(decide.claim(onTheSite(keyOf(started.body())),
                        java.time.Duration.ofMinutes(5)).orElseThrow(), null,
                List.of(Outcome.Write.upsert(query, media("media-released"))));
        assertEquals(null, decided.refused(), decided.toString());
        long changed = only(site, query).path("meta").path("versionId").asLong();
        site.syncRound();
        assertEquals(1, found(site, query),
                "the site let go of a result its own open work names when the decision ended");

        Executor releasing = new Executor("releaser", "1", "example.site", Scope.BASELINE);
        Lane release = site.fleetLane(CLINIC, RELEASE, releasing).orElseThrow();
        release.declare(new Declarations.Declared("jaam.lab", "release", releasing.name(),
                releasing.version(), releasing.provider(), releasing.scope(), releasing.name()));
        Run first = release.claim(startedOnTheSite(RELEASE + "/change/" + media + "/" + changed),
                java.time.Duration.ofMinutes(5)).orElseThrow();
        assertEquals(1, release.inputs(first).getOrDefault("result", List.of()).size(),
                "the release the decided result started does not reach it");
        release.committed(first, null, List.of());
        site.syncRound();
        Thread.sleep(5_100);
        site.retentionRound(CLINIC);
        assertEquals(0, found(site, query), "the site kept the result once its work ended");

        // Asked for before the site's next round has brought its record back.
        Run early = release.claim(releasedOnTheSite("Media/" + media, "early"),
                java.time.Duration.ofMinutes(5)).orElseThrow();
        assertThrows(Runs.NotHeld.class, () -> release.inputs(early),
                "the site handed over work whose record it has not brought back");
        Run waiting = onTheSite(early.key());
        assertEquals(Status.ON_HOLD, waiting.status(), waiting.toString());
        assertTrue(String.valueOf(waiting.statusReason()).contains("result: Media/" + media),
                "the work held back does not say what it waits for: " + waiting.statusReason());
        site.syncRound();
        assertEquals(1, found(site, query), "the site did not bring back what its work names");
        Run ready = onTheSite(early.key());
        assertEquals(Status.READY, ready.status(),
                "the work is not ready again once its record is back: " + ready);
        Run taken = release.claim(ready, java.time.Duration.ofMinutes(5)).orElseThrow();
        assertEquals(1, release.inputs(taken).getOrDefault("result", List.of()).size(),
                "the work does not reach the record brought back for it");
        release.committed(taken, null, List.of());

        // Asked for, and named nowhere: held back, then failed saying which.
        Run nowhere = release.claim(releasedOnTheSite("Media/" + java.util.UUID.randomUUID(),
                "nowhere"), java.time.Duration.ofMinutes(5)).orElseThrow();
        assertThrows(Runs.NotHeld.class, () -> release.inputs(nowhere));
        site.syncRound();
        Run failed = onTheSite(nowhere.key());
        assertEquals(Status.FAILED, failed.status(), failed.toString());
        assertTrue(String.valueOf(failed.statusReason()).contains("result: Media/"),
                "the failure does not say which input: " + failed.statusReason());
        site.syncRound();
        Run told = new Runs(cloud.runtime(CLINIC).orElseThrow().engine())
                .byKey("site" + Lanes.MIRROR_SEPARATOR + nowhere.key()).orElseThrow(() ->
                        new AssertionError("the site's failed run did not reach its tenant"));
        assertEquals(Status.FAILED, told.status(), told.toString());
        assertEquals(failed.statusReason(), told.statusReason());
    }

    @Test
    @Order(41)
    @DisplayName("the site lets go of a run it finished once its tenant has it and the run's "
            + "keeping is over, history and all, and keeps a run not kept long enough yet, one "
            + "its tenant does not have, and one still open")
    @Proving(DboPromises.SYNC_A_PLACE_KEEPS_ITS_FINISHED_WORK_ONLY_AS_LONG_AS_DECLARED_ONCE_ITS_TENANT_HAS_IT)
    void aPlaceKeepsItsFinishedWorkOnlyAsLongAsDeclaredOnceItsTenantHasIt() throws Exception {
        site.readsItsOriginThrough(CLINIC, connected());
        cloud.jengu.dbo.core.api.ObjectStore held = site.runtime(CLINIC).orElseThrow().engine();
        Runs onTheSite = new Runs(held);
        Runs atHome = new Runs(cloud.runtime(CLINIC).orElseThrow().engine());
        Run home = attemptedOnTheSite("kept-until-home");
        site.syncRound();
        String mirrored = "site" + Lanes.MIRROR_SEPARATOR + home.key();
        assertTrue(atHome.byKey(mirrored).isPresent(), "the site's run did not go home");
        // As a release before runs were marked left one it handed home.
        Run unmarked = attemptedOnTheSite("handed-before-marking");
        site.syncRound();
        assertTrue(atHome.byKey("site" + Lanes.MIRROR_SEPARATOR + unmarked.key()).isPresent(),
                "the site's run did not go home");
        unmarkedRun(siteDatabases.provision(TenantSpec.parse(HANDING_DECLARATION)).dataSource(),
                unmarked.id());

        // Performed with the origin away, and not handed home before the sweeps.
        Run away;
        site.readsItsOriginThrough(CLINIC, null);
        try {
            away = attemptedOnTheSite("kept-while-away");
        } finally {
            site.readsItsOriginThrough(CLINIC, connected());
        }
        Run open = onTheSite.filling(StepDeclaration.of(RECORD, "1", "r4")
                        .taking("specimen", "Observation"), RunKind.PIPELINE,
                "kept-while-open", java.util.Map.of("specimen", RunSlot.given(
                        "{\"resourceType\":\"Observation\",\"status\":\"registered\"}")));

        // The step declares no time, so the operator's week keeps it.
        site.letGoOfFinishedRuns(CLINIC, java.time.Instant.now().plus(
                java.time.Duration.ofDays(6)));
        assertTrue(onTheSite.byId(home.id()).isPresent(),
                "the site let go of a run before its keeping was over");
        assertTrue(onTheSite.byId(unmarked.id()).isPresent(),
                "the site let go of a run before its keeping was over");

        assertTrue(site.letGoOfFinishedRuns(CLINIC, java.time.Instant.now().plus(
                java.time.Duration.ofDays(8))) >= 1, "the site let go of nothing");
        assertTrue(onTheSite.byId(home.id()).isEmpty(),
                "the site kept a run its tenant has once its keeping was over");
        assertEquals(List.of(), held.history(WorkModel.TYPE, home.id()),
                "the site let go of a run and kept its history");
        assertTrue(onTheSite.byId(unmarked.id()).isEmpty(),
                "the site kept a run it handed home before runs were marked");
        assertTrue(atHome.byKey(mirrored).isPresent(),
                "the tenant lost the run the site let go of");
        assertTrue(onTheSite.byId(away.id()).isPresent(),
                "the site let go of a run its tenant does not have");
        assertTrue(onTheSite.byId(open.id()).isPresent(),
                "the site let go of a run still open");
    }

    /** Takes away the place's mark of one of its runs. */
    private static void unmarkedRun(javax.sql.DataSource place, String id) throws Exception {
        try (java.sql.Connection c = place.getConnection();
             java.sql.PreparedStatement ps = c.prepareStatement(
                     "DELETE FROM state.work_held_elsewhere WHERE object_id = ?::uuid")) {
            ps.setString(1, id);
            assertTrue(ps.executeUpdate() > 0, "the run was never marked");
        }
    }

    /** A run the site's watch starts on its own time, once it has. */
    private static Run startedOnTheSite(String key) throws InterruptedException {
        Runs runs = new Runs(site.runtime(CLINIC).orElseThrow().engine());
        long until = System.currentTimeMillis() + 60_000;
        java.util.Optional<Run> started;
        while ((started = runs.byKey(key)).isEmpty()) {
            assertTrue(System.currentTimeMillis() < until, "the site never started " + key);
            Thread.sleep(200);
        }
        return started.get();
    }

    /** The release the site starts itself over a result, and not yet taken. */
    private static Run releasedOnTheSite(String result, String found) {
        return new Runs(site.runtime(CLINIC).orElseThrow().engine()).filling(
                StepDeclaration.of(RELEASE, "1", "r4").taking("result", "Media"),
                RunKind.PIPELINE, "released-on-the-site-" + found,
                java.util.Map.of("result", RunSlot.referring(result)));
    }

    private static Run onTheSite(String key) {
        return new Runs(site.runtime(CLINIC).orElseThrow().engine()).byKey(key).orElseThrow(() ->
                new AssertionError("the site did not take the work its tenant handed it"));
    }

    /** A decision on what the site recorded, asked for at the tenant. */
    private static HttpResponse<String> decide(String result, String more, String token)
            throws Exception {
        return http.send(HttpRequest.newBuilder(
                        URI.create(base(cloud, CLINIC) + "/step/" + DECIDE))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"inputs\":{\"result\":\""
                                + result + "\"}" + more + "}")).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String keyOf(String started) {
        java.util.regex.Matcher key = java.util.regex.Pattern.compile("\"key\":\"([^\"]+)\"")
                .matcher(started);
        assertTrue(key.find(), started);
        return key.group(1);
    }

    /** What the clinic's runs label records by, a label several may share. */
    private static final String LABELS = "urn:dbo-test:label";

    private static Outcome.Write labelled(String label, String text) {
        return Outcome.Write.create("""
                {"resourceType":"Observation","status":"final","code":{"text":"%s"},
                 "identifier":[{"system":"%s","value":"%s"}]}""".formatted(text, LABELS, label));
    }

    /**
     * A record on the place alone, written outside any run, and the entry the
     * tenant's trail would hold had it declined it as kept on the place.
     *
     * @return its id on the place
     */
    private static String declinedBefore(String label) {
        String id = site.runtime(CLINIC).orElseThrow().engine().put(PutRequest.create(
                "Observation", """
                {"resourceType":"Observation","status":"final","code":{"text":"%s"},
                 "identifier":[{"system":"%s","value":"%s"}]}""".formatted(label, LABELS, label)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8))).id();
        ((cloud.jengu.dbo.policy.PolicyObjectStore) cloud.runtime(CLINIC).orElseThrow().engine())
                .recordCustom("write-back." + Lanes.Untaken.KEPT_ON_THE_PLACE, "Observation", id,
                        java.util.Map.of("place", "site",
                                "outcome", Lanes.Untaken.KEPT_ON_THE_PLACE),
                        null, "write-back site Observation/" + id + "/1");
        return id;
    }

    /** What the clinic names the specimens and media its tests write by. */
    private static final String SPECIMENS = "urn:dbo-test:specimen";
    /** The deployment's token for each node's own state. */
    private static final String OPS = "place-ops-token";

    private static Outcome.Write held(String type, String found) {
        return Outcome.Write.create(type.equals("Media") ? media(found) : """
                {"resourceType":"Specimen","status":"available",
                 "identifier":[{"system":"%s","value":"%s"}]}""".formatted(SPECIMENS, found));
    }

    private static String media(String found) {
        return """
                {"resourceType":"Media","status":"completed",
                 "identifier":[{"system":"%s","value":"%s"}],
                 "content":{"contentType":"text/plain"}}""".formatted(SPECIMENS, found);
    }

    private static int found(TenantRuntimeManager node, String query) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                read(node, CLINIC, query.replace("|", "%7C"))).path("entry").size();
    }

    /** How many versions the node says the place holds that its tenant does not. */
    private static long heldHereAlone(TenantRuntimeManager node) throws Exception {
        return heldHereAloneRow(node).path("versions").asLong();
    }

    /** What the node says the place holds that its tenant does not. */
    private static com.fasterxml.jackson.databind.JsonNode heldHereAloneRow(
            TenantRuntimeManager node) throws Exception {
        com.fasterxml.jackson.databind.JsonNode row = clinicRow(node);
        assertTrue(row.path("heldHereAlone").has("versions"),
                "the node does not say what the place holds alone: " + row);
        return row.path("heldHereAlone");
    }

    /** The node's row for the clinic, as the deployment's token reads it. */
    private static com.fasterxml.jackson.databind.JsonNode clinicRow(TenantRuntimeManager node)
            throws Exception {
        HttpResponse<String> answer = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + node.port() + "/runtime/tenants"))
                        .header("Authorization", "Bearer " + OPS).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, answer.statusCode(), answer.body());
        for (com.fasterxml.jackson.databind.JsonNode row : new com.fasterxml.jackson.databind
                .ObjectMapper().readTree(answer.body()).path("tenants")) {
            if (row.path("code").asText().equals(CLINIC)) {
                return row;
            }
        }
        throw new AssertionError("the node does not list " + CLINIC + ": " + answer.body());
    }

    /** A step of a process the clinic had none of until it was declared. */
    private static final String IMAGING = "jaam.imaging.read";

    private static String withImaging(String declaration) {
        return declaration.replace("\"steps\":[", "\"steps\":[{\"code\":\"" + IMAGING
                + "\",\"slots\":{\"image\":\"Observation\"},\"writes\":[\"Observation\"]},");
    }

    /** Scans until the node's clinic serves a declaration naming the step. */
    private static void declares(TenantRuntimeManager node, String step) {
        long until = System.currentTimeMillis() + 120_000;
        while (node.runtime(CLINIC).map(runtime -> runtime.spec().steps().stream()
                .noneMatch(declared -> declared.code().equals(step))).orElse(true)) {
            assertTrue(System.currentTimeMillis() < until, "the clinic never took the step "
                    + step + ": " + node.troubles().get(CLINIC));
            node.scanOnce();
        }
    }

    /** A run of the step, filled on the node and not yet taken. */
    private static Run filledAt(TenantRuntimeManager node, String step, String slot,
            String found) {
        return new Runs(node.runtime(CLINIC).orElseThrow().engine()).filling(
                StepDeclaration.of(step, "1", "r4").taking(slot, "Observation"),
                RunKind.PIPELINE, found,
                java.util.Map.of(slot, RunSlot.given(
                        "{\"resourceType\":\"Observation\",\"status\":\"registered\","
                                + "\"code\":{\"text\":\"" + slot + "\"}}")));
    }

    /** A run of the step, filled and performed on the node, writing what it found. */
    private static void performedAt(TenantRuntimeManager node, String step, String slot,
            String found) {
        Run run = filledAt(node, step, slot, found);
        Executor analyser = new Executor("analyser", "1", "example.site", Scope.BASELINE);
        Lane performing = node.fleetLane(CLINIC, step, analyser).orElseThrow();
        int last = step.lastIndexOf('.');
        performing.declare(new Declarations.Declared(step.substring(0, last),
                step.substring(last + 1), analyser.name(),
                analyser.version(), analyser.provider(), analyser.scope(), analyser.name()));
        Run held = performing.claim(run, java.time.Duration.ofMinutes(5)).orElseThrow();
        assertEquals(null, performing.committed(held, null, List.of(Outcome.Write.create("""
                {"resourceType":"Observation","status":"final","code":{"text":"%s"}}"""
                .formatted(found)))).refused(), "the node refused its own result");
    }

    /** A run of the site's own step, filled on the site and not yet taken. */
    private static Run filledOnTheSite(String found) {
        return new Runs(site.runtime(CLINIC).orElseThrow().engine()).filling(
                StepDeclaration.of(RECORD, "1", "r4").taking("specimen", "Observation"),
                RunKind.PIPELINE, found,
                java.util.Map.of("specimen", RunSlot.given(
                        "{\"resourceType\":\"Observation\",\"status\":\"registered\","
                                + "\"code\":{\"text\":\"specimen\"}}")));
    }

    /** That run, taken by the site's analyser and ended with the writes given. */
    private static Run committedOnTheSite(Run run, Outcome.Write... writes) {
        Executor analyser = new Executor("analyser", "1", "example.site", Scope.BASELINE);
        Lane analysing = site.fleetLane(CLINIC, RECORD, analyser).orElseThrow();
        analysing.declare(new Declarations.Declared("jaam.lab", "record",
                analyser.name(), analyser.version(), analyser.provider(), analyser.scope(),
                analyser.name()));
        Run held = analysing.claim(run, java.time.Duration.ofMinutes(5)).orElseThrow();
        return analysing.committed(held, null, List.of(writes));
    }

    private static String readContentText(TenantRuntimeManager node, String key)
            throws Exception {
        HttpResponse<String> read = http.send(HttpRequest.newBuilder(
                        URI.create(base(node, CLINIC) + "/blob/" + key))
                        .header("Authorization", "Bearer " + writer(node, CLINIC)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, read.statusCode(), key + ": " + read.body());
        return read.body();
    }

    /** An analyser's message the clinic could not take, put as it arrived. */
    private static HttpResponse<String> putContent(TenantRuntimeManager node, String query)
            throws Exception {
        return putContent(node, query, "MSH|^~\\&|ANALYSER|garbled");
    }

    private static HttpResponse<String> putContent(TenantRuntimeManager node, String query,
            String message) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base(node, CLINIC) + "/blob" + query))
                        .header("Content-Type", "text/plain")
                        .header("Authorization", "Bearer " + writer(node, CLINIC))
                        .POST(HttpRequest.BodyPublishers.ofString(message))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static int readContent(TenantRuntimeManager node, String key) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base(node, CLINIC) + "/blob/" + key))
                        .header("Authorization", "Bearer " + writer(node, CLINIC)).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    /** Content put three days ago, as far as its node's retention can tell. */
    private static void backdate(javax.sql.DataSource tenant, String key) throws Exception {
        try (java.sql.Connection c = tenant.getConnection();
             java.sql.PreparedStatement ps = c.prepareStatement("UPDATE state.blob SET "
                     + "written_at = now() - interval '3 days' WHERE key = ?::uuid")) {
            ps.setString(1, key);
            assertEquals(1, ps.executeUpdate(), "no content to backdate under " + key);
        }
    }

    /** Who runs the deployment, on both nodes alike, and the steps it runs for every tenant. */
    private static final String OPERATOR = "haldur";
    private static final String UPKEEP = "bench-upkeep";
    private static final String BENCH_WITHHELD = "fleet.bench.withheld";
    private static final String BENCH_NAMED = "fleet.bench.named";
    private static final String OPERATOR_DECLARATION = """
            {"code":"%s","face":"r4","types":[
               {"name":"Observation","identity":"internal","handling":"operational"}],
             "purposes":{"%s":"Keeping the clinic's benches calibrated, by the provider alone"},
             "fleetSteps":[
               {"code":"%s","slots":{"record":"Reference(Observation)"},"opens":["record"],
                "posture":"not-until-approved","registerPurpose":"%s"},
               {"code":"%s","slots":{"record":"Reference(Observation)"},"opens":["record"],
                "registerPurpose":"%s"}]}"""
            .formatted(OPERATOR, UPKEEP, BENCH_WITHHELD, UPKEEP, BENCH_NAMED, UPKEEP);

    /** The withheld step asked for on the site, for an observation the site holds. */
    private static RunInitiator.Started startWithheldOnTheSite() {
        String record = site.runtime(CLINIC).orElseThrow().engine().put(PutRequest.create(
                "Observation", OBSERVATION.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .id();
        return site.runInitiator().start(CLINIC, BENCH_WITHHELD,
                java.util.Map.of("record", "Observation/" + record));
    }

    private static java.util.Set<String> benchDigests(TenantRuntimeManager node) {
        java.util.Set<String> digests = new java.util.TreeSet<>();
        node.fleetRegister(CLINIC).stream().filter(row -> row.step().startsWith("fleet.bench."))
                .forEach(row -> digests.add(row.digest()));
        return digests;
    }

    private static java.util.Set<String> benchSteps(List<FleetRegister.Row> rows) {
        java.util.Set<String> steps = new java.util.TreeSet<>();
        rows.stream().map(FleetRegister.Row::step).filter(step -> step.startsWith("fleet.bench."))
                .forEach(steps::add);
        return steps;
    }

    /** The clinic's register, as the given node's door reads it. */
    private static com.fasterxml.jackson.databind.JsonNode register(TenantRuntimeManager node)
            throws Exception {
        HttpResponse<String> read = http.send(HttpRequest.newBuilder(
                        URI.create(base(node, CLINIC) + "/register"))
                        .header("Authorization", "Bearer " + registrar(node)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, read.statusCode(), read.body());
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(read.body());
    }

    /** Exactly what the body names, authorised at the given node's door. */
    private static HttpResponse<String> authorise(TenantRuntimeManager node, String body)
            throws Exception {
        return http.send(HttpRequest.newBuilder(
                        URI.create(base(node, CLINIC) + "/register/authorisation"))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + registrar(node))
                        .PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String registrar(TenantRuntimeManager node) {
        node.authority(CLINIC).ensureClient("registrar", "registrar-secret",
                List.of("configuration"));
        return clientToken(node, CLINIC, "registrar", "registrar-secret");
    }

    /**
     * The clinic's bench, recorded at home and on the site alike by what it
     * says and under ids each store minted for itself: the tenant's id.
     */
    private static String theBench() throws Exception {
        String query = "Location?identifier=" + BENCHES + "|bench-1";
        if (!read(cloud, CLINIC, query.replace("|", "%7C")).contains("\"Location\"")) {
            String bench = """
                    {"resourceType":"Location","name":"bench one",
                     "identifier":[{"system":"%s","value":"bench-1"}]}""".formatted(BENCHES);
            assertEquals(201, post(cloud, CLINIC, "Location", bench));
            assertEquals(201, post(site, CLINIC, "Location", bench));
        }
        String home = only(cloud, query).path("id").asText();
        assertNotEquals(home, only(site, query).path("id").asText(),
                "the bench has one id in both stores, so nothing here crosses a boundary");
        return home;
    }

    /**
     * The one entry on the tenant's trail saying a write-back of that run on
     * the site was not taken: one, however often the site handed it.
     */
    private static com.fasterxml.jackson.databind.JsonNode writeBack(String found)
            throws Exception {
        String run = "site" + Lanes.MIRROR_SEPARATOR + RECORD + "/" + found;
        List<com.fasterxml.jackson.databind.JsonNode> said = new java.util.ArrayList<>();
        for (com.fasterxml.jackson.databind.JsonNode entry : new com.fasterxml.jackson.databind
                .ObjectMapper().readTree(read(cloud, CLINIC, "AuditEvent?_count=1000"))
                .path("entry")) {
            com.fasterxml.jackson.databind.JsonNode event = entry.path("resource");
            if (event.path("type").path("code").asText().startsWith("write-back.")
                    && event.path("entity").toString().contains("\"" + run + "\"")) {
                said.add(event);
            }
        }
        assertEquals(1, said.size(), "write-backs of " + run + " on the tenant's trail: " + said);
        return said.get(0);
    }

    /** The one observation at home whose code reads so. */
    private static com.fasterxml.jackson.databind.JsonNode observed(String text) throws Exception {
        List<com.fasterxml.jackson.databind.JsonNode> found = new java.util.ArrayList<>();
        for (com.fasterxml.jackson.databind.JsonNode entry : new com.fasterxml.jackson.databind
                .ObjectMapper().readTree(read(cloud, CLINIC, "Observation?_count=1000"))
                .path("entry")) {
            if (text.equals(entry.path("resource").path("code").path("text").asText())) {
                found.add(entry.path("resource"));
            }
        }
        assertEquals(1, found.size(), "observations at home reading '" + text + "': " + found);
        return found.get(0);
    }

    /** The one record a search on the clinic finds on that node. */
    private static com.fasterxml.jackson.databind.JsonNode only(TenantRuntimeManager node,
            String query) throws Exception {
        com.fasterxml.jackson.databind.JsonNode bundle = new com.fasterxml.jackson.databind
                .ObjectMapper().readTree(read(node, CLINIC, query.replace("|", "%7C")));
        assertEquals(1, bundle.path("entry").size(), query + " found " + bundle);
        return bundle.path("entry").path(0).path("resource");
    }

    private static int times(String found, String in) {
        return in.split(java.util.regex.Pattern.quote(found), -1).length - 1;
    }

    private static String canonical(String name) {
        return "http://example.org/vallamaa/" + name;
    }

    /**
     * Whether the clinic on that node holds the county's code system by that
     * name. Searched by its canonical, because the face is thousands of code
     * systems and a first page holds none of the county's; and an entry is
     * asked for, because the search's own link names the canonical anyway.
     */
    private static boolean holds(TenantRuntimeManager node, String name) throws Exception {
        return read(node, CLINIC, "CodeSystem?url=" + canonical(name))
                .contains("\"resourceType\":\"CodeSystem\"");
    }

    private static String codeSystem(String name) {
        return """
                {"resourceType":"CodeSystem","url":"%s","name":"%s","status":"active",
                 "content":"complete","concept":[{"code":"a","display":"A"}]}"""
                .formatted(canonical(name), name.replace("-", ""));
    }

    private static TenantState.State stateOf(TenantRuntimeManager node, String code) {
        return node.tenantStates().stream().filter(state -> state.code().equals(code))
                .map(TenantState::state).findFirst().orElse(null);
    }

    private static int post(TenantRuntimeManager node, String code, String type, String body)
            throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base(node, code) + "/fhir/" + type))
                        .header("Authorization", "Bearer " + writer(node, code))
                        .header("Content-Type", "application/fhir+json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private static String read(TenantRuntimeManager node, String code, String type)
            throws Exception {
        HttpResponse<String> answer = http.send(HttpRequest.newBuilder(
                        URI.create(base(node, code) + "/fhir/" + type))
                        .header("Authorization", "Bearer " + writer(node, code)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, answer.statusCode(), answer.body());
        return answer.body();
    }

    private static String writer(TenantRuntimeManager node, String code) throws Exception {
        node.authority(code).ensureClient("writer", "writer-secret",
                List.of("system/*.read", "system/*.write"));
        return clientToken(node, code, "writer", "writer-secret");
    }

    private static String clientToken(TenantRuntimeManager node, String code, String client,
            String secret) {
        try {
            return Extracted.tokenIn(http.send(HttpRequest.newBuilder(
                            URI.create(base(node, code) + "/oidc/token"))
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "grant_type=client_credentials&client_id=" + client
                                            + "&client_secret=" + secret)).build(),
                    HttpResponse.BodyHandlers.ofString()).body());
        } catch (Exception unreachable) {
            throw new IllegalStateException(unreachable);
        }
    }

    private static String base(TenantRuntimeManager node, String code) {
        return "http://127.0.0.1:" + node.port() + "/t/" + code;
    }

    // ===================================== calls from the cloud to the site (decision 014)

    /** The step a doctor in the cloud asks the site live: a subject found in what the site reaches. */
    private static final String FIND = "jaam.subject.find";
    /** Where the panel a doctor signs in to is sent back to. */
    private static final String PANEL = "http://127.0.0.1:1/panel";

    /** The doctor's token from the cloud, once they are set up and signed in. */
    private static String doctor;
    /** Who the doctor is at the cloud. */
    private static String doctorPractitioner;
    /** What the site's answerer was asked, by whom. */
    private static final List<String> answered = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * The clinic, on both nodes, gaining a step answered live and the purpose it serves, a doctor signed in at the
     * cloud, the purpose agreed, and the site holding its line for calls with something to answer them. Last in the
     * class, as the declarations change where they stand.
     */
    private static void callsReady() throws Exception {
        if (doctor != null) {
            return;
        }
        for (Path dir : List.of(cloudDir, siteDir)) {
            Path declared = dir.resolve(CLINIC + ".json");
            Files.writeString(declared, withCalls(Files.readString(declared)));
        }
        declares(cloud, FIND);
        declares(site, FIND);

        doctorPractitioner = created(cloud, "Practitioner",
                "{\"resourceType\":\"Practitioner\",\"name\":[{\"family\":\"Tamm\",\"given\":[\"Mari\"]}]}");
        String person = created(cloud, "Person", """
                {"resourceType":"Person","link":[{"target":{"reference":"Practitioner/%s"}}]}"""
                .formatted(doctorPractitioner));
        created(cloud, "PractitionerRole", """
                {"resourceType":"PractitionerRole","practitioner":{"reference":"Practitioner/%s"},
                 "code":[{"coding":[{"system":"urn:dbo-test:role","code":"doctor"}]}]}"""
                .formatted(doctorPractitioner));
        TenantAuthority authority = cloud.authority(CLINIC);
        authority.ensureRoleGrant("doctor", List.of("user/*.read", "work/" + FIND));
        authority.ensureLocalCredential("mari", "mari-tamm-1987", person);
        authority.ensureClient("panel", "panel-secret", List.of("user/*.read", "work/" + FIND), "confidential",
                List.of(PANEL));
        doctor = signedIn("mari", "mari-tamm-1987");

        assertEquals(200, authorise(cloud, "{\"rows\":[],\"purposes\":[\"find-subject\"]}").statusCode());
        long until = System.currentTimeMillis() + 60_000;
        while (!site.registerStanding(CLINIC).now().steps().contains(FIND)) {
            assertTrue(System.currentTimeMillis() < until, "the purpose agreed in the cloud never stood on the site: "
                    + site.registerStanding(CLINIC).now());
            site.syncRound();
        }

        site.answers(new Calls.Answerer() {
            @Override
            public String kind() {
                return FIND;
            }

            @Override
            public java.util.Map<String, Object> answer(Calls.Asker asker,
                    java.util.Map<String, Object> slots) {
                return answered(asker, slots).fields();
            }

            @Override
            public Calls.Answer answered(
                    Calls.Asker asker, java.util.Map<String, Object> slots) {
                answered.add(asker.person() + " " + slots.get("code"));
                // More than the step declares it answers, as a system the site reaches would say.
                return new Calls.Answer(java.util.Map.of("reference", "PID-77",
                        "found", 1, "name", "Mari Maasikas"), "PID-77", 1);
            }
        });
        site.callsThrough(CLINIC, lane.origin().calls());
        long held = System.currentTimeMillis() + 30_000;
        while (!cloud.calls(CLINIC).orElseThrow().connected("site")) {
            assertTrue(System.currentTimeMillis() < held, "the site never held its line for calls");
            Thread.sleep(20);
        }
    }

    /** The clinic's declaration with the step answered live, the purpose it serves and the records a person is. */
    private static String withCalls(String declaration) {
        if (declaration.contains("\"" + FIND + "\"")) {
            return declaration;
        }
        assertTrue(declaration.contains("\"steps\":["), declaration);
        // The clinic's own types, the list of {"name":...}; its dependencies name theirs in lists of strings.
        java.util.regex.Matcher types = java.util.regex.Pattern.compile("\"types\":\\[(\\s*)\\{\"name\"")
                .matcher(declaration);
        assertTrue(types.find(), declaration);
        String withTypes = declaration.substring(0, types.start()) + "\"types\":["
                + "{\"name\":\"Parameters\",\"identity\":\"internal\",\"handling\":\"operational\"},"
                + "{\"name\":\"Person\",\"identity\":\"internal\",\"handling\":\"operational\"},"
                + types.group(1) + "{\"name\"" + declaration.substring(types.end());
        return withTypes
                .replaceFirst("\\{\"code\":\"" + CLINIC + "\",",
                        "{\"code\":\"" + CLINIC + "\",\"purposes\":{\"find-subject\":"
                                + "\"A doctor finds a person in what the site reaches\"},")
                .replace("\"steps\":[", "\"steps\":[{\"code\":\"" + FIND + "\",\"slots\":{\"code\":\"Parameters\"},"
                        + "\"live\":{\"answers\":[\"reference\",\"found\"]},\"registerPurpose\":\"find-subject\"},");
    }

    @Test
    @Order(50)
    @DisplayName("a doctor signed in at the cloud asks the site a question live and has its answer, only the fields "
            + "the step declares, checked by the site against the cloud's keys")
    @Proving({DboPromises.SYNC_A_PLACE_ANSWERS_ITS_ORIGINS_CALL_WITHIN_SECONDS,
            DboPromises.SYNC_A_PLACE_ANSWERS_ONLY_A_PERSON_ITS_ORIGIN_SIGNED_IN,
            DboPromises.PROC_A_CALL_IS_ANSWERED_ONLY_WITHIN_WHAT_ITS_STEP_DECLARES})
    void aDoctorAtTheCloudAsksTheSiteLive() throws Exception {
        callsReady();

        long began = System.nanoTime();
        PlaceCalls.Outcome outcome = cloud.calls(CLINIC).orElseThrow()
                .ask("site", FIND, java.util.Map.of("code", "38001010000"), doctor);
        java.time.Duration took = java.time.Duration.ofNanos(System.nanoTime() - began);

        assertTrue(outcome instanceof PlaceCalls.Outcome.Answered, "not answered: " + outcome);
        java.util.Map<String, Object> fields = ((PlaceCalls.Outcome.Answered) outcome).fields();
        assertEquals(java.util.Set.of("reference", "found"), fields.keySet(), "the answer carried what the step "
                + "does not declare: " + fields);
        assertEquals("PID-77", fields.get("reference"));
        assertEquals(1, ((Number) fields.get("found")).intValue());
        assertTrue(took.toSeconds() < 5, "answered in " + took);
        assertTrue(answered.contains("Practitioner/" + doctorPractitioner + " 38001010000"),
                "the site's answerer was not told who asked: " + answered);
    }

    @Test
    @Order(51)
    @DisplayName("a call the cloud asks with a system's token, or the site does not answer, is refused, and "
            + "nothing at the site answers it")
    @Proving({DboPromises.SYNC_A_PLACE_ANSWERS_ONLY_A_PERSON_ITS_ORIGIN_SIGNED_IN,
            DboPromises.SYNC_A_CALL_TO_A_PLACE_THAT_CANNOT_ANSWER_IS_TOLD_SO})
    void aCallNoPersonAsksIsRefused() throws Exception {
        callsReady();
        int before = answered.size();
        PlaceCalls calls = cloud.calls(CLINIC).orElseThrow();

        assertEquals(new PlaceCalls.Outcome.Failed(
                        "this place could not check who asked"),
                calls.ask("site", FIND, java.util.Map.of("code", "1"), writer(cloud, CLINIC)));
        assertTrue(calls.ask("site", "jaam.device.state", java.util.Map.of(), doctor)
                        instanceof PlaceCalls.Outcome.NotConnected,
                "a kind the site does not answer");
        assertTrue(calls.ask("elsewhere", FIND, java.util.Map.of(), doctor)
                        instanceof PlaceCalls.Outcome.NotConnected,
                "a place holding no line");
        assertEquals(before, answered.size(), "something at the site answered a refused call");
    }

    @Test
    @Order(52)
    @DisplayName("every call is on the site's trail as the doctor who asked, naming whom it was about by the "
            + "answering system's reference and nothing that was asked, and the entry reaches the cloud")
    @Proving(DboPromises.SYNC_EVERY_CALL_TO_A_PLACE_IS_ON_ITS_TRAIL)
    void aCallIsOnTheSitesTrailAndComesHome() throws Exception {
        callsReady();
        cloud.calls(CLINIC).orElseThrow().ask("site", FIND, java.util.Map.of("code", "48712120000"), doctor);

        String newest = read(site, CLINIC, "AuditEvent?_sort=-date&_count=5");
        assertTrue(newest.contains("\"code\":\"call\"") && newest.contains("Practitioner/" + doctorPractitioner),
                "the call is not on the site's trail as the doctor who asked: " + newest);
        // The newest call on the site's trail, as its door lists it, read as the store keeps it.
        String newestCall = null;
        for (com.fasterxml.jackson.databind.JsonNode found : new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(newest).path("entry")) {
            if ("call".equals(found.path("resource").path("type").path("code").asText())) {
                newestCall = found.path("resource").path("id").asText();
                break;
            }
        }
        assertTrue(newestCall != null, "no call among the site's newest entries: " + newest);
        String entry = new String(site.runtime(CLINIC).orElseThrow().engine().get("AuditEntry", newestCall)
                .orElseThrow().payload(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(entry.contains("\"" + FIND + "\"") && entry.contains("PID-77"),
                "the site's entry does not name the step and whom it was about: " + entry);
        assertTrue(entry.contains("\"outcome\":\"answered\"") || entry.contains("answered"), entry);
        assertTrue(!entry.contains("48712120000") && !entry.contains("Maasikas"),
                "what was asked or answered went on the site's trail: " + entry);

        long until = System.currentTimeMillis() + 60_000;
        while (!read(cloud, CLINIC, "AuditEvent?_sort=-date&_count=50").contains("Practitioner/" + doctorPractitioner)) {
            assertTrue(System.currentTimeMillis() < until, "the call's entry never reached the cloud");
            site.syncRound();
        }
    }

    @Test
    @Order(53)
    @DisplayName("the doctor the site answered signs in on none of its pages: the site's own authority takes no "
            + "token the cloud signed")
    @Proving(DboPromises.SYNC_A_PLACE_ANSWERS_ONLY_A_PERSON_ITS_ORIGIN_SIGNED_IN)
    void theCloudsDoctorSignsInOnNoneOfTheSitesPages() throws Exception {
        callsReady();

        assertTrue(site.authority(CLINIC).validate(doctor).isEmpty(),
                "the site's authority took a token the cloud signed");
        HttpResponse<String> page = http.send(HttpRequest.newBuilder(
                        URI.create(base(site, CLINIC) + "/fhir/Observation"))
                        .header("Authorization", "Bearer " + doctor).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, page.statusCode(), page.body());
        assertTrue(cloud.authority(CLINIC).validate(doctor).isPresent(), "the doctor is not signed in at the cloud");
    }

    /** What the cloud signs a person in with: their login and password, through the panel, for its token. */
    private static String signedIn(String login, String password) throws Exception {
        HttpResponse<String> given = http.send(HttpRequest.newBuilder(
                        URI.create(base(cloud, CLINIC) + "/oidc/authorize/login"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("client_id=panel&redirect_uri="
                                + java.net.URLEncoder.encode(PANEL, java.nio.charset.StandardCharsets.UTF_8)
                                + "&login=" + login + "&password=" + password)).build(),
                HttpResponse.BodyHandlers.ofString());
        String location = given.headers().firstValue("Location").orElseThrow(
                () -> new AssertionError("no code: " + given.statusCode() + " " + given.body()));
        String code = location.replaceAll(".*[?&]code=([^&]+).*", "$1");
        HttpResponse<String> tokens = http.send(HttpRequest.newBuilder(
                        URI.create(base(cloud, CLINIC) + "/oidc/token"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("grant_type=authorization_code&client_id=panel"
                                + "&client_secret=panel-secret&code=" + code + "&redirect_uri="
                                + java.net.URLEncoder.encode(PANEL, java.nio.charset.StandardCharsets.UTF_8)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, tokens.statusCode(), tokens.body());
        String token = Extracted.tokenIn(tokens.body());
        String claims = new String(java.util.Base64.getUrlDecoder().decode(token.split("\\.")[1]),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(claims.contains("\"fhirUser\":\"Practitioner/") && claims.contains("work/" + FIND),
                "the doctor's token does not name them, or the step: " + claims);
        return token;
    }

    /** A record written at the node's clinic, by its id. */
    private static String created(TenantRuntimeManager node, String type, String body) throws Exception {
        HttpResponse<String> written = http.send(HttpRequest.newBuilder(
                        URI.create(base(node, CLINIC) + "/fhir/" + type))
                        .header("Authorization", "Bearer " + writer(node, CLINIC))
                        .header("Content-Type", "application/fhir+json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, written.statusCode(), written.body());
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(written.body()).path("id").asText();
    }
}
