package cloud.jengu.dbo.harness;

import cloud.jengu.dbo.core.api.Caller;
import cloud.jengu.dbo.core.api.Criteria;
import cloud.jengu.dbo.core.api.EnvelopeValue;
import cloud.jengu.dbo.core.api.Identifier;
import cloud.jengu.dbo.core.api.PutRequest;
import cloud.jengu.dbo.core.api.PutResult;
import cloud.jengu.dbo.core.api.TypeRegistration;
import cloud.jengu.dbo.policy.AuditModel;
import cloud.jengu.dbo.policy.PolicyObjectStore;
import cloud.jengu.dbo.policy.TenantPolicies;
import cloud.jengu.dbo.postgres.PgObjectStore;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.testmodel.GadgetModel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.postgresql.ds.PGSimpleDataSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A lab system's mirror writes each of its orders and results by what identifies it — update it, or create it —
 * and every such write's lookup of the record it lands on was recorded as a read of its own: half of the mirror's
 * trail, thousands of entries a day saying a run looked at what it was about to write. The lookup returns an id and
 * nothing of what the record holds; the write names the record. Reads of what a record holds stay recorded.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AConditionalWritesLookupIsPartOfTheWriteIT {

    private PgObjectStore engine;
    private PolicyObjectStore store;

    @BeforeAll
    void up() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(SharedPostgres.urlFor("AConditionalWritesLookupIsPartOfTheWriteIT"));
        ds.setUser(SharedPostgres.get().getUsername());
        ds.setPassword(SharedPostgres.get().getPassword());
        List<TypeRegistration> types = new ArrayList<>(GadgetModel.registrations());
        types.addAll(AuditModel.registrations());
        engine = new PgObjectStore(ds, types);
        store = new PolicyObjectStore(engine, new TenantPolicies(TenantPolicies.AuditLevel.WRITES,
                TenantPolicies.Discipline.STANDARD, Map.of(), Map.of()));
    }

    private long searchesRecorded() {
        return engine.select(Criteria.of("AuditEntry").eq("interaction", EnvelopeValue.of("search")).limit(1_000))
                .size();
    }

    @Test
    @DisplayName("finding which record a write lands on by its identity is part of the write, never a read on the "
            + "trail; a lookup that returns what the record holds is still recorded")
    @Proving(DboPromises.POL_A_CONDITIONAL_WRITES_LOOKUP_IS_PART_OF_THE_WRITE)
    void aConditionalWritesLookupIsPartOfTheWrite() {
        PutResult written = store.put(PutRequest.create("Gadget", ("{\"serial\":\"g-1\",\"vendor\":\"acme\","
                + "\"name\":\"one\",\"weightGrams\":1}").getBytes(StandardCharsets.UTF_8)));
        Identifier serial = new Identifier(GadgetModel.SERIAL_SYSTEM, "g-1");

        try (Caller.InRun run = Caller.underRun("edge.lab.mirror/mirror/1")) {
            long before = searchesRecorded();
            assertEquals(List.of(written.id()), store.idsOf("Gadget", List.of(serial)), "not the record found");
            assertEquals(before, searchesRecorded(), "finding the record a write lands on was recorded as a read");

            assertEquals(1, store.getByIdentifier("Gadget", List.of(serial)).size());
            assertEquals(before + 1, searchesRecorded(), "a read of what the record holds was not recorded");
        }
    }
}
