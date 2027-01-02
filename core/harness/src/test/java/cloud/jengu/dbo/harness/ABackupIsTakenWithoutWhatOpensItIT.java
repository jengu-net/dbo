package cloud.jengu.dbo.harness;

import cloud.jengu.dbo.core.api.Envelope;
import cloud.jengu.dbo.core.api.EnvelopeExtractor;
import cloud.jengu.dbo.core.api.Handling;
import cloud.jengu.dbo.core.api.IdentityClass;
import cloud.jengu.dbo.core.api.PutRequest;
import cloud.jengu.dbo.core.api.TypeRegistration;
import cloud.jengu.dbo.maintenance.SealedArchive;
import cloud.jengu.dbo.maintenance.TenantExport;
import cloud.jengu.dbo.postgres.PgObjectStore;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tenant backed up every night by whoever keeps the store, with nothing in
 * their hands that opens what they keep: the archive is sealed to the owner's
 * public key, and only the owner's private key brings it back.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ABackupIsTakenWithoutWhatOpensItIT {

    private static final String DOMAIN = "nightly";
    private static final EnvelopeExtractor PLAIN = (typeName, payload) -> new Envelope();
    private static final List<TypeRegistration> TYPES = List.of(
            new TypeRegistration("Note", DOMAIN, IdentityClass.INTERNAL, Set.of(),
                    Handling.operational(), PLAIN, List.of()));

    private final KeyPair owner = SealedArchive.ownerKeyPair();
    private PGSimpleDataSource ds;

    @BeforeAll
    void up() throws Exception {
        ds = database("backup_without_opening");
        new PgObjectStore(ds, TYPES).put(PutRequest.create("Note",
                "{\"said\":\"only the owner reads this\"}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    @Timeout(300)
    @DisplayName("a backup taken with the owner's public key opens with their private key, "
            + "whole")
    @Proving(DboPromises.MNT_BACKUP_TAKEN_WITHOUT_WHAT_OPENS_IT)
    void theOwnersPrivateKeyOpensIt() throws Exception {
        byte[] archive = backedUp(owner.getPublic().getEncoded());

        TreeSet<String> entries = entriesOf(archive, owner.getPrivate().getEncoded());
        assertTrue(entries.contains("state/Note.ndjson"),
                "the owner's private key should bring back what was taken: " + entries);
        assertTrue(!new String(archive, StandardCharsets.ISO_8859_1).contains("only the owner"),
                "what the tenant wrote is readable in the file whoever keeps it holds");
    }

    @Test
    @Timeout(300)
    @DisplayName("the key the backup was taken with opens nothing, and neither does another "
            + "owner's")
    @Proving(DboPromises.MNT_BACKUP_TAKEN_WITHOUT_WHAT_OPENS_IT)
    void whatTookItCannotOpenIt() throws Exception {
        byte[] archive = backedUp(owner.getPublic().getEncoded());

        assertThrows(IllegalArgumentException.class,
                () -> entriesOf(archive, owner.getPublic().getEncoded()),
                "the public key a backup was taken with opened it, so whoever takes the "
                        + "backups can read them");
        assertThrows(IllegalArgumentException.class,
                () -> entriesOf(archive, SealedArchive.ownerKeyPair().getPrivate().getEncoded()),
                "somebody else's private key opened the owner's backup");
    }

    @Test
    @Timeout(300)
    @DisplayName("an archive sealed under the owner's master key still opens with it")
    @Proving(DboPromises.MNT_BACKUP_TAKEN_WITHOUT_WHAT_OPENS_IT)
    void aMasterKeyArchiveStillOpens() throws Exception {
        byte[] master = new byte[32];
        new SecureRandom().nextBytes(master);
        byte[] archive = backedUp(master);

        assertTrue(entriesOf(archive, master).contains("state/Note.ndjson"),
                "an archive sealed the way every archive was sealed before no longer opens");
        assertThrows(IllegalArgumentException.class,
                () -> entriesOf(archive, owner.getPrivate().getEncoded()),
                "a private key opened an archive sealed under a master key");
    }

    private byte[] backedUp(byte[] ownerKey) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        TenantExport.export(ds, DOMAIN, ownerKey, out, TYPES, TenantExport.Kind.BACKUP,
                (payload, id, versionId) -> new String(payload, StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static TreeSet<String> entriesOf(byte[] sealed, byte[] key) throws Exception {
        TreeSet<String> names = new TreeSet<>();
        try (InputStream plain = SealedArchive.opening(new ByteArrayInputStream(sealed), key);
             ZipInputStream zip = new ZipInputStream(plain)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                names.add(entry.getName());
            }
        }
        return names;
    }

    private static PGSimpleDataSource database(String name) throws Exception {
        String jdbcUrl = SharedPostgres.urlFor("ABackupIsTakenWithoutWhatOpensItIT");
        try (Connection c = DriverManager.getConnection(jdbcUrl,
                SharedPostgres.get().getUsername(), SharedPostgres.get().getPassword());
             var st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            st.execute("CREATE DATABASE " + name);
        }
        PGSimpleDataSource target = new PGSimpleDataSource();
        target.setUrl(jdbcUrl.substring(0, jdbcUrl.lastIndexOf('/') + 1) + name);
        target.setUser(SharedPostgres.get().getUsername());
        target.setPassword(SharedPostgres.get().getPassword());
        return target;
    }
}
