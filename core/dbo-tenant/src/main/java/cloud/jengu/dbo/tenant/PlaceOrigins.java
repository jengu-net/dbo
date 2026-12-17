package cloud.jengu.dbo.tenant;

import cloud.jengu.dbo.core.api.Domains;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Where a record a place's run produced came from, kept in the same
 * bookkeeping every streamed copy's source is kept in — so a reader of the
 * record is told which place made it, and a search can ask for one place's.
 */
final class PlaceOrigins {

    private PlaceOrigins() {}

    static void note(DataSource ds, String domain, String id, String place, String type,
            long version) {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     INSERT INTO %s_sync_origin
                       (object_id, dependency, type, source_version_id, applied_payload_version,
                        synced_at)
                     VALUES (?, ?, ?, ?, NULL, now())
                     ON CONFLICT (object_id) DO UPDATE SET
                       dependency = EXCLUDED.dependency,
                       source_version_id = EXCLUDED.source_version_id,
                       synced_at = now()""".formatted(Domains.tables(domain)))) {
            ps.setObject(1, UUID.fromString(id));
            ps.setString(2, place);
            ps.setString(3, type);
            ps.setLong(4, version);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("where " + type + "/" + id + " came from could not "
                    + "be noted", e);
        }
    }

    /** Of the records named, those this place made and handed home, as they were filed then. */
    static java.util.Set<String> madeBy(DataSource ds, String domain, String place,
            java.util.Collection<String> ids) {
        java.util.Set<String> made = new java.util.HashSet<>();
        java.util.List<UUID> asked = new java.util.ArrayList<>();
        for (String id : ids) {
            try {
                asked.add(UUID.fromString(id));
            } catch (IllegalArgumentException notOurs) {
                // not an id this store mints: nothing a place made
            }
        }
        if (asked.isEmpty()) {
            return made;
        }
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT object_id::text FROM %s_sync_origin WHERE dependency = ? AND object_id = ANY(?)"""
                     .formatted(Domains.tables(domain)))) {
            ps.setString(1, place);
            ps.setArray(2, c.createArrayOf("uuid", asked.toArray()));
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    made.add(rs.getString(1));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("which records " + place + " made could not be read", e);
        }
        return made;
    }
}
