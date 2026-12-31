package cloud.jengu.dbo.policy;

import cloud.jengu.dbo.core.api.Domains;
import cloud.jengu.dbo.core.api.Identifier;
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
 * What a tenant keeps in its store a while and then hands to its archive before it leaves: its trail, and its
 * finished runs.
 *
 * <p>An entry is written once and never altered; the one way it leaves the store is this. Each day of the trail,
 * once it is over, is written to a file in the tenant's archive — its entries in the order they happened, each with
 * its chain hash, compressed — and the store keeps its account of it: the file, its SHA-256 and how many entries it
 * holds ({@link AuditModel#HAND_OFF}). When the store's own time for a day is past, the day's entries are let go, and
 * the trail says so in one entry naming the file.
 *
 * <p>An entry is filed by when it happened, and a site's entries arrive when the site is back: a day can grow after
 * it was handed off. So a day is let go only when its file holds what the store holds — one that grew is written
 * again first — and entries that arrive for a day already let go go to a file of their own before they leave. A day
 * not handed off is never let go: an archive that is away stops the letting go and loses nothing. The archive's files
 * are let go after their own time, never while the store still holds their day.
 */
public final class HandOff {

    /** How long after a day ends it is handed off: what was being written at midnight has been stored. */
    static final Duration SETTLED = Duration.ofHours(1);

    /** How many days one round hands off: a trail kept for months is caught up over hours, not in one go. */
    static final int DAYS_AT_ONCE = 7;

    /** How many entries one round lets go of, a day whole: the round stops before a day once it has this many. */
    static final int LET_GO_AT_ONCE = 500_000;

    private static final int BATCH = 10_000;
    private static final String SUFFIX = ".jsonl.gz";

    /**
     * What is handed off: its domain, its type, the word its files and accounts go by, and which of its records may
     * leave — every entry of the trail; of the runs, only one that is over, that open work does not name, and none of
     * whose parts is still open.
     */
    public enum Kind {
        TRAIL(AuditModel.DOMAIN, "AuditEntry", "audit", ""),
        RUNS(cloud.jengu.dbo.work.WorkModel.DOMAIN, cloud.jengu.dbo.work.WorkModel.TYPE, "runs", "Run/");

        final String domain;
        final String type;
        final String word;
        final String accountPrefix;

        Kind(String domain, String type, String word, String accountPrefix) {
            this.domain = domain;
            this.type = type;
            this.word = word;
            this.accountPrefix = accountPrefix;
        }
    }

    /** The statuses a run is over in, as its envelope holds them. */
    private static final String OVER = "('completed','failed','cancelled','rejected')";

    private final DataSource dataSource;
    private final String tenant;
    private final TenantPolicies.AuditArchive archive;
    private final PolicyObjectStore store;
    private final Kind kind;
    private final java.util.function.Supplier<java.util.Set<String>> needed;
    private java.util.Set<String> neededNow = java.util.Set.of();

    /** The tenant's trail. */
    public HandOff(DataSource dataSource, String tenant, TenantPolicies.AuditArchive archive,
            PolicyObjectStore store) {
        this(dataSource, tenant, archive, store, Kind.TRAIL, java.util.Set::of);
    }

    /**
     * @param needed for runs, the ids of those open work still names, asked once a round; never let go
     */
    public HandOff(DataSource dataSource, String tenant, TenantPolicies.AuditArchive archive,
            PolicyObjectStore store, Kind kind, java.util.function.Supplier<java.util.Set<String>> needed) {
        this.dataSource = dataSource;
        this.tenant = tenant;
        this.archive = archive;
        this.store = store;
        this.kind = kind;
        this.needed = needed;
    }

    /** What this hands off. */
    public Kind kind() {
        return kind;
    }

    /** Which of the kind's records may leave, of the rows named {@code d}; its parameter, if any, bound last. */
    private String eligible() {
        if (kind != Kind.RUNS) {
            return "";
        }
        // Whether a run has a part still open is answered for all runs at once, the open parts read once and
        // joined to the runs by key, rather than the parts searched again for every run the statement passes
        // over: a store with many runs whose parts never end paid one search per finished run, and a round took
        // hours of the database. The parts' type is the kind's own, written in, so the question does not depend on
        // the row asking it and is asked once.
        return " " + """
                 AND (d.envelope->'status'->0->>'v') IN %1$s AND NOT (d.id::text = ANY(?))
                 AND NOT EXISTS (SELECT 1 FROM %2$s_data c
                   CROSS JOIN LATERAL jsonb_array_elements(CASE jsonb_typeof(c.envelope->'parent')
                     WHEN 'array' THEN c.envelope->'parent' ELSE '[]'::jsonb END) p
                   WHERE c.type = '%3$s' AND coalesce(c.envelope->'status'->0->>'v', '') NOT IN %1$s
                     AND p->>'t' = 'str' AND p->>'v' = d.envelope->'key'->0->>'v')"""
                .formatted(OVER, Domains.tables(kind.domain), kind.type).replace('\n', ' ');
    }

    /** Binds what {@link #eligible} asks, at this position; the next position. */
    private int bindEligible(Connection c, PreparedStatement ps, int at) throws SQLException {
        if (kind == Kind.RUNS) {
            ps.setArray(at++, c.createArrayOf("text", neededNow.toArray()));
        }
        return at;
    }

    /** What one round did: the days handed off, the entries let go, and the days whose files were let go. */
    public record Round(List<LocalDate> handedOff, long letGo, List<LocalDate> expired) {
    }

    /** One file of a day: the day's own, or one of the entries that arrived after the day was let go. */
    public record Part(String file, String sha256, long entries) {
    }

    /**
     * One day's account, as the store keeps it: its file, the files of what arrived after it was let go, whether it
     * was, and whether its files have gone.
     */
    public record Handed(String id, long version, LocalDate day, Part file, List<Part> late, boolean letGo,
            boolean expired) {

        /** Every file of the day. */
        public List<Part> parts() {
            List<Part> all = new ArrayList<>();
            all.add(file);
            all.addAll(late);
            return all;
        }
    }

    /** Hands off what is due, lets go of what is handed off and past the store's time, and of expired files. */
    public Round round(Instant now) {
        neededNow = kind == Kind.RUNS ? needed.get().stream()
                .map(ref -> ref.substring(ref.indexOf('/') + 1)).collect(java.util.stream.Collectors.toSet())
                : java.util.Set.of();
        List<LocalDate> handed = handOff(now, DAYS_AT_ONCE);
        long letGo = letGo(now, LET_GO_AT_ONCE);
        return new Round(handed, letGo, expire(now));
    }

    /** The days of the trail that are over and settled, handed off, the oldest first, {@code most} at most. */
    public List<LocalDate> handOff(Instant now, int most) {
        List<LocalDate> done = new ArrayList<>();
        LocalDate last = LocalDate.ofInstant(now.minus(SETTLED), ZoneOffset.UTC).minusDays(1);
        for (LocalDate day : days(last.plusDays(1))) {
            if (done.size() >= most) {
                break;
            }
            if (handed(day).isPresent()) {
                continue;
            }
            Part file = write(day, file(day));
            store.put(PutRequest.create(AuditModel.HAND_OFF, json(kind.accountPrefix + day, file, List.of(), false,
                    false)));
            done.add(day);
        }
        return done;
    }

    /** The store's account of a day handed off, where there is one. */
    public Optional<Handed> handed(LocalDate day) {
        List<StoredObject> found = store.getByIdentifier(AuditModel.HAND_OFF,
                List.of(new Identifier(AuditModel.HAND_OFF_SYSTEM, kind.accountPrefix + day)));
        return found.stream().filter(s -> !s.deleted()).findFirst().map(HandOff::handed);
    }

    private static Handed handed(StoredObject stored) {
        Map<?, ?> n = (Map<?, ?>) Json.parse(new String(stored.payload(), StandardCharsets.UTF_8));
        List<Part> late = new ArrayList<>();
        if (n.get("late") instanceof List<?> parts) {
            parts.forEach(p -> late.add(part((Map<?, ?>) p)));
        }
        String day = String.valueOf(n.get("day"));
        return new Handed(stored.id(), stored.versionId(), LocalDate.parse(day.substring(day.indexOf('/') + 1)), part(n),
                late, Boolean.TRUE.equals(n.get("letGo")), Boolean.TRUE.equals(n.get("expired")));
    }

    private static Part part(Map<?, ?> n) {
        return new Part(String.valueOf(n.get("file")), String.valueOf(n.get("sha256")),
                Long.parseLong(String.valueOf(n.get("entries"))));
    }

    private static byte[] json(String day, Part file, List<Part> late, boolean letGo, boolean expired) {
        StringBuilder json = new StringBuilder("{\"day\":\"").append(day).append("\",").append(fields(file))
                .append(",\"late\":[");
        for (int i = 0; i < late.size(); i++) {
            json.append(i == 0 ? "" : ",").append('{').append(fields(late.get(i))).append('}');
        }
        json.append("],\"letGo\":").append(letGo).append(",\"expired\":").append(expired).append('}');
        return json.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String fields(Part part) {
        return "\"file\":" + quoted(part.file()) + ",\"sha256\":\"" + part.sha256() + "\",\"entries\":"
                + part.entries();
    }

    private void update(Handed handed, Part file, List<Part> late, boolean letGo, boolean expired) {
        store.put(new PutRequest(AuditModel.HAND_OFF, handed.id(), handed.version(),
                json(kind.accountPrefix + handed.day(), file, late, letGo, expired)));
    }

    /** The file a day is handed off to. */
    public Path file(LocalDate day) {
        return Path.of(archive.folder(), tenant, String.valueOf(day.getYear()), tenant + "-" + kind.word + "-" + day + SUFFIX);
    }

    /** The file of the entries that arrived for a day after it was let go, the {@code n}th such. */
    Path lateFile(LocalDate day, int n) {
        return Path.of(archive.folder(), tenant, String.valueOf(day.getYear()),
                tenant + "-" + kind.word + "-" + day + "-late-" + n + SUFFIX);
    }

    /** Writes the store's entries of a day to a file, whole or not at all. */
    private Part write(LocalDate day, Path file) {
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
        return new Part(file.toString(), sha256, entries);
    }

    /**
     * The day's records, each version a line, in the order they happened: an entry of the trail is its one version,
     * a run every version it went through. How many records.
     */
    private long write(LocalDate day, OutputStream out) throws IOException {
        long n = 0;
        String last = null;
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            String sql = kind == Kind.TRAIL ? """
                    SELECT d.id, d.version_id, d.last_updated, d.payload, d.chain_hash FROM %1$s_data d
                    WHERE d.type = ? AND d.last_updated >= ? AND d.last_updated < ?%3$s
                    ORDER BY d.last_updated, d.id""" : """
                    SELECT h.id, h.version_id, h.last_updated, h.payload, h.chain_hash FROM %2$s h
                    JOIN %1$s_data d ON d.id = h.id
                    WHERE d.type = ? AND d.last_updated >= ? AND d.last_updated < ?%3$s
                    ORDER BY d.last_updated, h.id, h.version_id""";
            try (PreparedStatement ps = c.prepareStatement(sql.formatted(Domains.tables(kind.domain),
                    Domains.historyTables(kind.domain) + "_history", eligible()))) {
                ps.setFetchSize(2_000);
                ps.setString(1, kind.type);
                ps.setTimestamp(2, Timestamp.from(start(day)));
                ps.setTimestamp(3, Timestamp.from(start(day.plusDays(1))));
                bindEligible(c, ps, 4);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        byte[] chain = rs.getBytes(5);
                        out.write(("{\"id\":\"" + rs.getString(1) + "\",\"version\":" + rs.getLong(2)
                                + ",\"at\":\"" + rs.getTimestamp(3).toInstant() + "\",\"chain\":"
                                + (chain == null ? "null" : "\"" + HexFormat.of().formatHex(chain) + "\"")
                                + ",\"entry\":").getBytes(StandardCharsets.UTF_8));
                        out.write(rs.getBytes(4));
                        out.write("}\n".getBytes(StandardCharsets.UTF_8));
                        if (!rs.getString(1).equals(last)) {
                            n++;
                            last = rs.getString(1);
                        }
                    }
                }
            } finally {
                c.rollback();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the " + kind.word + " of " + day + " could not be read", e);
        }
        return n;
    }

    /**
     * Lets go of the entries of each day handed off whose time in the store is past, a day whole, stopping before a
     * day once {@code most} are let go. A day that grew since its file was written is written again first; entries
     * that arrived for a day already let go are written to a file of their own first. A day not handed off stays.
     */
    public long letGo(Instant now, long most) {
        LocalDate horizon = LocalDate.ofInstant(now.minus(archive.keepInStore()), ZoneOffset.UTC);
        long removed = 0;
        for (LocalDate day : days(horizon)) {
            if (removed >= most) {
                break;
            }
            Optional<Handed> found = handed(day);
            if (found.isEmpty()) {
                continue; // never let go of what is not handed off
            }
            Handed handed = found.get();
            long held = count(day);
            Part file = handed.file();
            List<Part> late = new ArrayList<>(handed.late());
            Part named;
            if (!handed.letGo()) {
                if (held != file.entries()) {
                    file = write(day, file(day)); // it grew since: the day's file is written again, whole
                }
                named = file;
            } else {
                named = write(day, lateFile(day, late.size() + 1)); // arrived after the day was let go
                late.add(named);
            }
            if (named.entries() != held) {
                continue; // grew while being written: the next round writes it again
            }
            update(handed, file, late, true, false);
            long gone = remove(day);
            removed += gone;
            store.recordCustom(kind.word + "-let-go", AuditModel.HAND_OFF, handed.id(), Map.of(
                    "day", day.toString(), "removed", String.valueOf(gone), "file", named.file(),
                    "sha256", named.sha256()));
        }
        return removed;
    }

    /** Lets go of a day's entries, every one the store holds. */
    private long remove(LocalDate day) {
        String tables = Domains.tables(kind.domain);
        long removed = 0;
        try (Connection c = dataSource.getConnection()) {
            while (true) {
                List<UUID> ids = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("""
                        SELECT d.id FROM %s_data d WHERE d.type = ? AND d.last_updated >= ? AND d.last_updated < ?%s
                        LIMIT ?""".formatted(tables, eligible()))) {
                    ps.setString(1, kind.type);
                    ps.setTimestamp(2, Timestamp.from(start(day)));
                    ps.setTimestamp(3, Timestamp.from(start(day.plusDays(1))));
                    ps.setInt(bindEligible(c, ps, 4), BATCH);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            ids.add((UUID) rs.getObject(1));
                        }
                    }
                }
                if (ids.isEmpty()) {
                    return removed;
                }
                c.setAutoCommit(false);
                try {
                    java.sql.Array these = c.createArrayOf("uuid", ids.toArray());
                    for (String sql : List.of(
                            "DELETE FROM %s_held_elsewhere WHERE object_id = ANY(?)".formatted(tables),
                            "DELETE FROM %s_kept_on_the_place WHERE object_id = ANY(?)".formatted(tables),
                            "DELETE FROM %s_history WHERE id = ANY(?)".formatted(
                                    Domains.historyTables(kind.domain)),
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
            throw new IllegalStateException("the " + kind.word + " of " + day + " could not be let go", e);
        }
    }

    /** Lets go of the archive's files past their time, where the tenant gave them one; the days whose files went. */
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
        String prefix = tenant + "-" + kind.word + "-";
        java.util.TreeMap<LocalDate, List<Path>> byDay = new java.util.TreeMap<>();
        try (var walk = Files.walk(root, 2)) {
            walk.forEach(p -> {
                String name = p.getFileName().toString();
                if (name.startsWith(prefix) && name.endsWith(SUFFIX)
                        && name.length() >= prefix.length() + 10) {
                    try {
                        byDay.computeIfAbsent(LocalDate.parse(name.substring(prefix.length(),
                                prefix.length() + 10)), d -> new ArrayList<>()).add(p);
                    } catch (java.time.format.DateTimeParseException notOurs) {
                        // a file of somebody else's
                    }
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("the archive " + root + " could not be read", e);
        }
        for (Map.Entry<LocalDate, List<Path>> files : byDay.headMap(horizon).entrySet()) {
            LocalDate day = files.getKey();
            if (count(day) > 0) {
                continue; // a file is never let go while the store still holds the day it is the copy of
            }
            for (Path file : files.getValue()) {
                try {
                    Files.delete(file);
                } catch (IOException e) {
                    throw new UncheckedIOException("the archive's file " + file + " could not be let go", e);
                }
            }
            handed(day).ifPresent(h -> {
                update(h, h.file(), h.late(), h.letGo(), true);
                store.recordCustom(kind.word + "-archive-expired", AuditModel.HAND_OFF, h.id(), Map.of(
                        "day", day.toString(), "files", String.valueOf(files.getValue().size())));
            });
            expired.add(day);
        }
        return expired;
    }

    /**
     * Every day before {@code before} the store holds entries of that may leave, the oldest first: read once, so a
     * round costs one pass over the store however many days it has handed off and still keeps.
     */
    private List<LocalDate> days(LocalDate before) {
        List<LocalDate> days = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT DISTINCT (d.last_updated AT TIME ZONE 'UTC')::date FROM %s_data d
                     WHERE d.type = ? AND d.last_updated < ?%s ORDER BY 1"""
                     .formatted(Domains.tables(kind.domain), eligible()))) {
            ps.setString(1, kind.type);
            ps.setTimestamp(2, Timestamp.from(start(before)));
            bindEligible(c, ps, 3);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    days.add(rs.getObject(1, LocalDate.class));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the days of the " + kind.word + " could not be read", e);
        }
        return days;
    }

    /** How many entries the store holds of a day. */
    public long count(LocalDate day) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     SELECT count(*) FROM %s_data d WHERE d.type = ? AND d.last_updated >= ? AND d.last_updated < ?%s"""
                     .formatted(Domains.tables(kind.domain), eligible()))) {
            ps.setString(1, kind.type);
            ps.setTimestamp(2, Timestamp.from(start(day)));
            ps.setTimestamp(3, Timestamp.from(start(day.plusDays(1))));
            bindEligible(c, ps, 4);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the " + kind.word + " of " + day + " could not be counted", e);
        }
    }

    private static Instant start(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private static String quoted(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
