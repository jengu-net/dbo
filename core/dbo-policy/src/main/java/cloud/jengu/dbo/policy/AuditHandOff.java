package cloud.jengu.dbo.policy;

import cloud.jengu.dbo.core.api.Domains;
import cloud.jengu.dbo.core.api.Identifier;
import cloud.jengu.dbo.core.api.ObjectStore;
import cloud.jengu.dbo.core.api.PutRequest;
import cloud.jengu.dbo.core.api.StoredObject;

import javax.sql.DataSource;
import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

/**
 * The tenant's trail handed to its archive before it leaves the store.
 *
 * <p>An entry is written once and never altered; the one way it leaves the store is this. Each day of the trail,
 * once it is over, is written to a file in the tenant's archive — its entries in the order they were stored, each
 * with its chain hash, compressed — and the store keeps its account of it: the file, its SHA-256 and how many entries
 * it holds ({@link AuditModel#HAND_OFF}). When the store's own time for a day is past, the day's entries are let go,
 * and the trail says so in one entry naming the file. A day not handed off is never let go, and neither is one found
 * to hold more entries than its file: an archive that is away, or a day that grew, stops the letting go and loses
 * nothing. The archive's files are let go after their own time.
 */
public final class AuditHandOff {

    /** How long after a day ends it is handed off: what was being written at midnight has been stored. */
    static final Duration SETTLED = Duration.ofHours(1);

    /** How many days one round hands off: a trail kept for months is caught up over hours, not in one go. */
    static final int DAYS_AT_ONCE = 7;

    /** How many entries one round lets go of. */
    static final int LET_GO_AT_ONCE = 500_000;

    private static final int BATCH = 10_000;

    private final DataSource dataSource;
    private final String tenant;
    private final TenantPolicies.AuditArchive archive;
    private final PolicyObjectStore store;

    public AuditHandOff(DataSource dataSource, String tenant, TenantPolicies.AuditArchive archive,
            PolicyObjectStore store) {
        this.dataSource = dataSource;
        this.tenant = tenant;
        this.archive = archive;
        this.store = store;
    }

    /**
     * What one round did: the days handed off, the entries let go, the files let go, and the days held back from
     * being let go because they hold more entries than their file.
     */
    public record Round(List<LocalDate> handedOff, long letGo, List<LocalDate> expired, List<LocalDate> heldBack) {
    }

    /** One day's account, as the store keeps it. */
    public record Handed(String id, long version, LocalDate day, String file, String sha256, long entries,
            boolean expired) {
    }

    /** Hands off what is due, lets go of what is handed off and past the store's time, and of expired files. */
    public Round round(Instant now) {
        List<LocalDate> heldBack = new ArrayList<>();
        List<LocalDate> handed = handOff(now, DAYS_AT_ONCE);
        long letGo = letGo(now, LET_GO_AT_ONCE, heldBack);
        return new Round(handed, letGo, expire(now), heldBack);
    }

    /** The days of the trail that are over and settled, handed off, the oldest first, {@code most} at most. */
    public List<LocalDate> handOff(Instant now, int most) {
        List<LocalDate> done = new ArrayList<>();
        LocalDate last = LocalDate.ofInstant(now.minus(SETTLED), ZoneOffset.UTC).minusDays(1);
        Optional<LocalDate> oldest = oldestDay();
        for (LocalDate day = oldest.orElse(null); day != null && !day.isAfter(last) && done.size() < most;
                day = day.plusDays(1)) {
            if (handed(day).isPresent() || count(day) == 0) {
                continue;
            }
            handOff(day, null);
            done.add(day);
        }
        return done;
    }

    /** The store's account of a day handed off, where there is one. */
    public Optional<Handed> handed(LocalDate day) {
        List<StoredObject> found = store.getByIdentifier(AuditModel.HAND_OFF,
                List.of(new Identifier(AuditModel.HAND_OFF_SYSTEM, day.toString())));
        return found.stream().filter(s -> !s.deleted()).findFirst().map(AuditHandOff::handed);
    }

    private static Handed handed(StoredObject stored) {
        Object n = Json.parse(new String(stored.payload(), StandardCharsets.UTF_8));
        return new Handed(stored.id(), stored.versionId(), LocalDate.parse(Json.str(n, "day")), Json.str(n, "file"),
                Json.str(n, "sha256"), Long.parseLong(String.valueOf(((Map<?, ?>) n).get("entries"))),
                Boolean.TRUE.equals(((Map<?, ?>) n).get("expired")));
    }

    /** The file a day is handed off to. */
    public Path file(LocalDate day) {
        return Path.of(archive.folder(), tenant, String.valueOf(day.getYear()),
                tenant + "-audit-" + day + ".jsonl.gz");
    }

    private Handed handOff(LocalDate day, Handed before) {
        Path file = file(day);
        long entries;
        String sha256;
        try {
            Files.createDirectories(file.getParent());
            Path part = file.resolveSibling(file.getFileName() + ".part");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (FileOutputStream out = new FileOutputStream(part.toFile())) {
                GZIPOutputStream gzip = new GZIPOutputStream(new DigestOutputStream(
                        new BufferedOutputStream(out, 1 << 16), digest), 1 << 16);
                entries = write(day, gzip);
                gzip.finish();
                gzip.flush();
                out.getFD().sync();
            }
            Files.move(part, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            sha256 = HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new UncheckedIOException("the trail of " + day + " could not be handed to " + file, e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        String json = "{\"day\":\"" + day + "\",\"file\":" + quoted(file.toString()) + ",\"sha256\":\"" + sha256
                + "\",\"entries\":" + entries + "}";
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        StoredObject written = before == null
                ? store.get(AuditModel.HAND_OFF, store.put(PutRequest.create(AuditModel.HAND_OFF, payload)).id())
                        .orElseThrow()
                : store.get(AuditModel.HAND_OFF, store.put(new PutRequest(AuditModel.HAND_OFF, before.id(),
                        before.version(), payload)).id()).orElseThrow();
        return handed(written);
    }

    /** The day's entries, each a line, in the order they were stored; how many. */
    private long write(LocalDate day, OutputStream out) throws IOException {
        long n = 0;
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT id, version_id, last_updated, payload, chain_hash FROM %s_data
                    WHERE type = 'AuditEntry' AND last_updated >= ? AND last_updated < ?
                    ORDER BY last_updated, id""".formatted(Domains.tables(AuditModel.DOMAIN)))) {
                ps.setFetchSize(2_000);
                ps.setTimestamp(1, Timestamp.from(start(day)));
                ps.setTimestamp(2, Timestamp.from(start(day.plusDays(1))));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        byte[] chain = rs.getBytes(5);
                        out.write(("{\"id\":\"" + rs.getString(1) + "\",\"version\":" + rs.getLong(2)
                                + ",\"at\":\"" + rs.getTimestamp(3).toInstant() + "\",\"chain\":"
                                + (chain == null ? "null" : "\"" + HexFormat.of().formatHex(chain) + "\"")
                                + ",\"entry\":").getBytes(StandardCharsets.UTF_8));
                        out.write(rs.getBytes(4));
                        out.write("}\n".getBytes(StandardCharsets.UTF_8));
                        n++;
                    }
                }
            } finally {
                c.rollback();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the trail of " + day + " could not be read", e);
        }
        return n;
    }

    /**
     * Lets go of the entries of each day handed off whose time in the store is past, {@code most} at most; a day
     * holding more entries than its file is held back and named.
     */
    public long letGo(Instant now, long most, List<LocalDate> heldBack) {
        LocalDate horizon = LocalDate.ofInstant(now.minus(archive.keepInStore()), ZoneOffset.UTC);
        long removed = 0;
        Optional<LocalDate> oldest = oldestDay();
        for (LocalDate day = oldest.orElse(null); day != null && day.isBefore(horizon) && removed < most;
                day = day.plusDays(1)) {
            Optional<Handed> handed = handed(day);
            if (handed.isEmpty()) {
                continue; // never let go of what is not handed off
            }
            long held = count(day);
            if (held == 0) {
                continue;
            }
            if (held > handed.get().entries()) {
                heldBack.add(day);
                continue;
            }
            long gone = remove(day, most - removed);
            removed += gone;
            store.recordCustom("audit-let-go", AuditModel.HAND_OFF, handed.get().id(), Map.of(
                    "day", day.toString(), "removed", String.valueOf(gone), "file", handed.get().file(),
                    "sha256", handed.get().sha256()));
        }
        return removed;
    }

    private long remove(LocalDate day, long most) {
        String tables = Domains.tables(AuditModel.DOMAIN);
        long removed = 0;
        try (Connection c = dataSource.getConnection()) {
            while (removed < most) {
                List<UUID> ids = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("""
                        SELECT id FROM %s_data WHERE type = 'AuditEntry' AND last_updated >= ? AND last_updated < ?
                        LIMIT ?""".formatted(tables))) {
                    ps.setTimestamp(1, Timestamp.from(start(day)));
                    ps.setTimestamp(2, Timestamp.from(start(day.plusDays(1))));
                    ps.setInt(3, (int) Math.min(BATCH, most - removed));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            ids.add((UUID) rs.getObject(1));
                        }
                    }
                }
                if (ids.isEmpty()) {
                    break;
                }
                c.setAutoCommit(false);
                try {
                    java.sql.Array these = c.createArrayOf("uuid", ids.toArray());
                    for (String sql : List.of(
                            "DELETE FROM %s_held_elsewhere WHERE object_id = ANY(?)".formatted(tables),
                            "DELETE FROM %s_kept_on_the_place WHERE object_id = ANY(?)".formatted(tables),
                            "DELETE FROM %s_history WHERE id = ANY(?)".formatted(
                                    Domains.historyTables(AuditModel.DOMAIN)),
                            "DELETE FROM %s_identifier WHERE object_id = ANY(?)".formatted(tables),
                            "DELETE FROM %s_reference WHERE owner_id = ANY(?)".formatted(tables),
                            "DELETE FROM %s_data WHERE id = ANY(?)".formatted(tables))) {
                        try (PreparedStatement ps = c.prepareStatement(sql)) {
                            ps.setArray(1, these);
                            ps.executeUpdate();
                        }
                    }
                    c.commit();
                } catch (SQLException e) {
                    c.rollback();
                    throw e;
                } finally {
                    c.setAutoCommit(true);
                }
                removed += ids.size();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the trail of " + day + " could not be let go", e);
        }
        return removed;
    }

    /** Lets go of the archive's files past their time, where the tenant gave them one; the days whose file went. */
    public List<LocalDate> expire(Instant now) {
        List<LocalDate> expired = new ArrayList<>();
        if (archive.keepArchived() == null) {
            return expired;
        }
        LocalDate horizon = LocalDate.ofInstant(now.minus(archive.keepArchived()), ZoneOffset.UTC);
        Path root = Path.of(archive.folder(), tenant);
        if (!Files.isDirectory(root)) {
            return expired;
        }
        String prefix = tenant + "-audit-";
        List<Path> files;
        try (var walk = Files.walk(root, 2)) {
            files = walk.filter(p -> {
                String name = p.getFileName().toString();
                return name.startsWith(prefix) && name.endsWith(".jsonl.gz");
            }).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException("the archive " + root + " could not be read", e);
        }
        for (Path file : files) {
            String name = file.getFileName().toString();
            LocalDate day;
            try {
                day = LocalDate.parse(name.substring(prefix.length(), name.length() - ".jsonl.gz".length()));
            } catch (java.time.format.DateTimeParseException notOurs) {
                continue;
            }
            if (!day.isBefore(horizon)) {
                continue;
            }
            Optional<Handed> handed = handed(day);
            if (handed.isPresent() && count(day) > 0) {
                continue; // a file is never let go while the store still holds the day it is the copy of
            }
            try {
                Files.delete(file);
            } catch (IOException e) {
                throw new UncheckedIOException("the archive's file " + file + " could not be let go", e);
            }
            handed.ifPresent(h -> {
                store.put(new PutRequest(AuditModel.HAND_OFF, h.id(), h.version(), ("{\"day\":\"" + day
                        + "\",\"file\":" + quoted(h.file()) + ",\"sha256\":\"" + h.sha256() + "\",\"entries\":"
                        + h.entries() + ",\"expired\":true}").getBytes(StandardCharsets.UTF_8)));
                store.recordCustom("audit-archive-expired", AuditModel.HAND_OFF, h.id(), Map.of(
                        "day", day.toString(), "file", h.file(), "sha256", h.sha256()));
            });
            expired.add(day);
        }
        return expired;
    }

    /** The day of the oldest entry the store holds. */
    private Optional<LocalDate> oldestDay() {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT min(last_updated) FROM %s_data WHERE type = 'AuditEntry'"
                     .formatted(Domains.tables(AuditModel.DOMAIN)));
             ResultSet rs = ps.executeQuery()) {
            Timestamp at = rs.next() ? rs.getTimestamp(1) : null;
            return Optional.ofNullable(at).map(t -> LocalDate.ofInstant(t.toInstant(), ZoneOffset.UTC));
        } catch (SQLException e) {
            throw new IllegalStateException("the trail's oldest day could not be read", e);
        }
    }

    /** How many entries the store holds of a day. */
    public long count(LocalDate day) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT count(*) FROM %s_data WHERE type = 'AuditEntry' AND last_updated >= ? AND last_updated < ?"""
                     .formatted(Domains.tables(AuditModel.DOMAIN)))) {
            ps.setTimestamp(1, Timestamp.from(start(day)));
            ps.setTimestamp(2, Timestamp.from(start(day.plusDays(1))));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the trail of " + day + " could not be counted", e);
        }
    }

    private static Instant start(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private static String quoted(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
