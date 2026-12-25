package cloud.jengu.dbo.harness;

import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.tenant.LocalDatabasePerTenantProvisioner;
import cloud.jengu.dbo.tenant.TenantRuntimeManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A search parameter a tenant takes from what it depends on is in force there, as one it wrote itself is: its
 * records are extracted under it, those it held before as well, and searched and sorted by it.
 *
 * <p>A world of its own because it is about a dependency's records reaching a tenant: a provider publishing a
 * parameter, and a lab taking it as it takes the provider's other definitions. Its tenants are named for this run,
 * because a tenant's database is named by its code and a database server may outlive the run that made it.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AParameterTakenFromADependencyIsInForceIT {

    private static final String RUN = Long.toString(
            java.util.concurrent.ThreadLocalRandom.current().nextLong(1L << 40), 36);
    private static final String PUBLISHER = "publisher-" + RUN;
    private static final String LAB = "lab-" + RUN;
    /** The face root the lab takes its version's own definitions from, as every hospital does. */
    private static final String ROOT = "root-" + RUN;

    private final HttpClient http = HttpClient.newHttpClient();
    private LocalDatabasePerTenantProvisioner databases;
    private TenantRuntimeManager manager;
    private Path dir;
    private Path management;
    /** Whether the publisher has written its parameter: a canonical is one record, written once. */
    private boolean published;
    private final byte[] kek = new byte[32];

    @BeforeAll
    void aPublisherAndALabTakingItsParameters() throws Exception {
        databases = new LocalDatabasePerTenantProvisioner(
                SharedPostgres.urlFor("AParameterTakenFromADependencyIsInForceIT"),
                SharedPostgres.get().getUsername(), SharedPostgres.get().getPassword());
        dir = Files.createTempDirectory("dbo-parameter");
        new java.security.SecureRandom().nextBytes(kek);
        manager = new TenantRuntimeManager(dir, databases, "127.0.0.1", 0, null,
                new TenantRuntimeManager.AuthorityConfig(kek, null));
        // The provider's managing tenant, which is what a tenant takes definitions from beside its face.
        management = Files.createTempDirectory("dbo-parameter-management").resolve(PUBLISHER + ".json");
        Files.writeString(management, """
                {"code":"%s","face":"r5","types":[
                  {"name":"SearchParameter","identity":"canonical","handling":"operational"}]}"""
                .formatted(PUBLISHER));
        manager.manages(management);
        Files.writeString(dir.resolve(ROOT + ".json"), """
                {"code":"%s","face":"r5","faceRoot":true,"types":[
                  {"name":"StructureDefinition","identity":"canonical","handling":"operational"},
                  {"name":"SearchParameter","identity":"canonical","handling":"operational"},
                  {"name":"ValueSet","identity":"canonical","handling":"operational"},
                  {"name":"CodeSystem","identity":"canonical","handling":"operational"}]}""".formatted(ROOT));
        Files.writeString(dir.resolve(LAB + ".json"), """
                {"code":"%s","face":"r5",
                 "dependencies":[{"name":"%s","face":true,
                                  "types":["StructureDefinition","SearchParameter","ValueSet","CodeSystem"]},
                                 {"name":"%s","types":["SearchParameter"]}],
                 "types":[{"name":"StructureDefinition","identity":"canonical","handling":"replicated"},
                          {"name":"SearchParameter","identity":"canonical","handling":"replicated"},
                          {"name":"ValueSet","identity":"canonical","handling":"replicated"},
                          {"name":"CodeSystem","identity":"canonical","handling":"replicated"},
                          {"name":"Specimen","identity":"internal","handling":"operational"}]}"""
                .formatted(LAB, ROOT, PUBLISHER));
        UntilServed.scan(manager, ROOT, LAB);
        for (String tenant : List.of(PUBLISHER, LAB)) {
            manager.authority(tenant).ensureClient("desk", "desk-secret",
                    List.of("system/*.read", "system/*.write"));
        }
    }

    @AfterAll
    void down() {
        if (manager != null) {
            manager.close();
        }
        SuiteDatabases.retire(databases);
    }

    @Test
    @DisplayName("a date parameter a lab takes from its publisher sorts the tubes it held before by it, the newest "
            + "received first, whatever order they were written in")
    @Proving(DboPromises.SRCH_A_PARAMETER_TAKEN_FROM_A_DEPENDENCY_IS_IN_FORCE)
    void aParameterTakenFromADependencySortsWhatTheTenantHolds() throws Exception {
        // Written in an order that is not their arrival's: the sort is by when each was received.
        for (String[] tube : new String[][] {{"T-2", "2026-12-16T09:00:00Z"}, {"T-3", "2026-12-16T10:00:00Z"},
                {"T-1", "2026-12-16T08:00:00Z"}}) {
            assertEquals(201, post(LAB, "Specimen", """
                    {"resourceType":"Specimen","identifier":[{"system":"urn:test:tube","value":"%s"}],
                     "receivedTime":"%s"}""".formatted(tube[0], tube[1])).statusCode());
        }

        published();
        // Only this test's tubes: the restart's own may be held already, received later than these.
        assertEquals(List.of("T-3", "T-2", "T-1"), sortedOnceInForce(3).stream().filter(t -> t.startsWith("T-"))
                        .toList(),
                "the lab did not sort its tubes by the parameter it took from its publisher");

        HttpResponse<String> since = get(LAB, "Specimen?received=ge2026-12-16T09:00:00Z");
        assertEquals(200, since.statusCode(), since.body());
        List<String> found = tubes(since.body()).stream().filter(t -> t.startsWith("T-")).toList();
        assertTrue(found.containsAll(List.of("T-2", "T-3")) && found.size() == 2,
                "the lab did not search its tubes by the parameter it took: " + since.body());
    }

    @Test
    @DisplayName("a tube the lab writes after the store restarts is found by the parameter it took before, though "
            + "nothing new arrives from its publisher")
    @Proving(DboPromises.SRCH_A_PARAMETER_HELD_IS_IN_FORCE_AFTER_A_RESTART)
    void aParameterHeldIsInForceAfterARestart() throws Exception {
        assertEquals(201, post(LAB, "Specimen", """
                {"resourceType":"Specimen","identifier":[{"system":"urn:test:tube","value":"R-1"}],
                 "receivedTime":"2027-01-02T08:00:00Z"}""").statusCode());
        published();
        waitUntilFound("Specimen?received=ge2027-01-02T00:00:00Z", "R-1");

        manager.close();
        manager = new TenantRuntimeManager(dir, databases, "127.0.0.1", 0, null,
                new TenantRuntimeManager.AuthorityConfig(kek, null));
        manager.manages(management);
        UntilServed.scan(manager, ROOT, LAB);

        assertEquals(201, post(LAB, "Specimen", """
                {"resourceType":"Specimen","identifier":[{"system":"urn:test:tube","value":"R-2"}],
                 "receivedTime":"2027-01-03T08:00:00Z"}""").statusCode());
        waitUntilFound("Specimen?received=ge2027-01-03T00:00:00Z", "R-2");
    }

    /** The publisher's parameter, written as the provider's configuration writes it: straight into its store. */
    private void published() {
        if (published) {
            return;
        }
        published = true;
        manager.runtime(PUBLISHER).orElseThrow().engine().put(cloud.jengu.dbo.core.api.PutRequest.create(
                "SearchParameter", """
                {"resourceType":"SearchParameter","url":"https://example.org/SearchParameter/specimen-received",
                 "name":"SpecimenReceived","status":"active","description":"When the lab received it.",
                 "code":"received","base":["Specimen"],"type":"date","expression":"Specimen.receivedTime"}"""
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    /** The lab's tubes sorted by when each was received, once the parameter is in force there. */
    private List<String> sortedOnceInForce(int atLeast) throws Exception {
        List<String> sorted = List.of();
        long giveUp = System.nanoTime() + java.time.Duration.ofSeconds(40).toNanos();
        while (System.nanoTime() < giveUp) {
            manager.syncRound();
            manager.shapesRound();
            HttpResponse<String> asked = get(LAB, "Specimen?_sort=-received&_count=10");
            if (asked.statusCode() == 200) {
                sorted = tubes(asked.body());
                if (sorted.size() >= atLeast) {
                    break;
                }
            }
            Thread.sleep(200);
        }
        return sorted;
    }

    /** Waits, running the rounds a node runs, until a search answers with the tube. */
    private void waitUntilFound(String query, String tube) throws Exception {
        String last = "";
        long giveUp = System.nanoTime() + java.time.Duration.ofSeconds(40).toNanos();
        while (System.nanoTime() < giveUp) {
            manager.syncRound();
            manager.shapesRound();
            HttpResponse<String> asked = get(LAB, query);
            last = asked.statusCode() + " " + asked.body();
            if (asked.statusCode() == 200 && tubes(asked.body()).contains(tube)) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError(tube + " was not found by " + query + ": " + last);
    }

    private HttpResponse<String> post(String tenant, String type, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base(tenant) + "/fhir/" + type))
                        .header("Authorization", "Bearer " + token(tenant))
                        .header("Content-Type", "application/fhir+json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String tenant, String query) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base(tenant) + "/fhir/" + query))
                        .header("Authorization", "Bearer " + token(tenant)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** The tubes a search answered with, in its order, by their identifier. */
    private static List<String> tubes(String bundle) {
        List<String> found = new ArrayList<>();
        Matcher m = Pattern.compile("\"urn:test:tube\",\\s*\"value\"\\s*:\\s*\"([^\"]+)\"").matcher(bundle);
        while (m.find()) {
            found.add(m.group(1));
        }
        return found;
    }

    private String token(String tenant) throws Exception {
        String body = http.send(HttpRequest.newBuilder(URI.create(base(tenant) + "/oidc/token"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "grant_type=client_credentials&client_id=desk&client_secret=desk-secret")).build(),
                HttpResponse.BodyHandlers.ofString()).body();
        Matcher m = Pattern.compile("\"access_token\":\"([^\"]*)\"").matcher(body);
        assertTrue(m.find(), "no token: " + body);
        return m.group(1);
    }

    private String base(String tenant) {
        return "http://127.0.0.1:" + manager.port() + "/t/" + tenant;
    }
}
