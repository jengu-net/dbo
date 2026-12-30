package cloud.jengu.dbo.harness;

import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.telemetry.Label;
import cloud.jengu.dbo.telemetry.Labels;
import cloud.jengu.dbo.telemetry.Telemetry;
import cloud.jengu.dbo.tenant.LocalDatabasePerTenantProvisioner;
import cloud.jengu.dbo.tenant.TenantDatabaseProvisioner;
import cloud.jengu.dbo.tenant.TenantSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Work waiting for a connection to a tenant's database is measured under that
 * tenant, by the pool the node really opens for it.
 */
@Tag("integration")
class AWaitForATenantsDatabaseIsTheTenantsIT {

    /** Keeps every number as one line: its name and its labels. */
    static final class Keeping implements Telemetry {
        final List<String> said = new CopyOnWriteArrayList<>();

        @Override
        public void counted(String name, long delta, Labels labels) {
            said.add(name + " " + labels.asMap());
        }

        @Override
        public void observed(String name, Duration took, Labels labels) {
            said.add(name + " " + labels.asMap());
        }

        @Override
        public void level(String name, long value, Labels labels) {
            said.add(name + " " + labels.asMap());
        }
    }

    @Test
    @DisplayName("taking and giving back a connection to a tenant's database is said under that "
            + "tenant: how long it waited, how many still wait, how long it was held")
    @Proving(DboPromises.OPS_A_WAIT_FOR_A_TENANTS_DATABASE_IS_THE_TENANTS)
    void aConnectionsWaitIsTheTenants() throws Exception {
        PostgreSQLContainer<?> postgres = SharedPostgres.get();
        Keeping keeping = new Keeping();
        LocalDatabasePerTenantProvisioner provisioner = new LocalDatabasePerTenantProvisioner(
                SharedPostgres.urlFor("AWaitForATenantsDatabaseIsTheTenantsIT"),
                postgres.getUsername(), postgres.getPassword(), null, keeping);
        TenantSpec spec = new TenantSpec("waits", "r4", List.of(new cloud.jengu.dbo.fhir.common.FhirTypeConfig(
                "Patient", cloud.jengu.dbo.core.api.IdentityClass.INTERNAL, java.util.Set.of(),
                cloud.jengu.dbo.core.api.Handling.operational())), false, null, null, null,
                List.of(), List.of(), null, List.of(), null, false, List.of());

        TenantDatabaseProvisioner.TenantDatabase db = provisioner.provision(spec);
        try (Connection connection = db.dataSource().getConnection()) {
            assertTrue(connection.isValid(5));
        }

        String tenant = "{" + Label.TENANT + "=waits}";
        assertTrue(keeping.said.contains("dbo.tenant.connection.wait " + tenant), keeping.said.toString());
        assertTrue(keeping.said.contains("dbo.tenant.connection.waiting " + tenant), keeping.said.toString());
        assertTrue(keeping.said.contains("dbo.tenant.connection.held " + tenant), keeping.said.toString());
    }
}
