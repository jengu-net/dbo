package cloud.jengu.dbo.fhir.element;

import org.hl7.fhir.r5.context.SimpleWorkerContext;
import org.hl7.fhir.utilities.npm.NpmPackage;
import org.hl7.fhir.validation.ValidatorUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The definitions this face carries, and the only place it gets them from
 * (REQ-DBO-VER-DEFINITIONS-TRAVEL-WITH-THE-FACE).
 *
 * <p>A version's shapes arrive as a package, and the obvious way to load one
 * is to name it and let the toolchain fetch it. A store must not: bringing a
 * tenant up would make a network call, write into a cache outside the store's
 * own state, and depend on what a registry served that day. So the packages
 * are pinned and digest-checked at build time and embedded in this bundle, and
 * a version whose packages are not carried is <b>refused rather than
 * fetched</b> — the failure a caller gets is the one they can act on.
 *
 * <p>What is carried is written by the build into {@code definitions/index},
 * so nothing here names a package or a version: pinning them in two places is
 * how a bundle comes to carry one thing and load another.
 */
public final class CarriedDefinitions {

    /** Where the build put them, inside this bundle. */
    private static final String INDEX = "/definitions/index";

    private CarriedDefinitions() {
    }

    /** One carried package: which version it belongs to, and what it is. */
    public record Carried(String fhirVersion, String name, String version, String file,
            boolean announced) {

        /** {@code hl7.fhir.r6.core#6.0.0-ballot5} — how a package is named everywhere else. */
        public String id() {
            return name + "#" + version;
        }
    }

    /** Everything this bundle carries, in the order the build pinned it. */
    public static List<Carried> carried() {
        InputStream index = CarriedDefinitions.class.getResourceAsStream(INDEX);
        if (index == null) {
            throw new IllegalStateException("this bundle carries no definition index at all — "
                    + "the build's index step did not run, and no version can be served");
        }
        List<Carried> out = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(index, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String[] parts = line.split("\\|");
                out.add(new Carried(parts[0], parts[1], parts[2], parts[3],
                        Boolean.parseBoolean(parts[4])));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the carried definitions index", e);
        }
        return List.copyOf(out);
    }

    /** Which versions this bundle can serve, for a refusal that says what would work. */
    public static Set<String> versions() {
        Set<String> versions = new LinkedHashSet<>();
        carried().forEach(c -> versions.add(c.fhirVersion()));
        return versions;
    }

    /**
     * The versions this bundle announces itself as the face for.
     *
     * <p>Carrying a version's definitions and owning its face are different
     * things: another bundle may serve a version through this facade while
     * keeping the halves that are genuinely its own. Announcing those too
     * would register two faces under one code, and which one served a tenant
     * would depend on ordering.
     */
    public static Set<String> announced() {
        Set<String> versions = new LinkedHashSet<>();
        carried().stream().filter(Carried::announced).forEach(c -> versions.add(c.fhirVersion()));
        return versions;
    }

    /** What is carried for one version — its core package first, then the rest. */
    public static List<Carried> forVersion(String fhirVersion) {
        List<Carried> packages = carried().stream()
                .filter(c -> c.fhirVersion().equals(fhirVersion))
                .toList();
        if (packages.isEmpty()) {
            throw new NotCarried(fhirVersion, versions());
        }
        return packages;
    }

    /**
     * A worker context holding one version's definitions, built from the
     * bundle's own bytes.
     *
     * <p>The loader is chosen by version rather than assumed: R6 definitions
     * are read by an R6-aware loader, and handing them to the wrong one is how
     * a package loads and then means something else.
     */
    /**
     * The same definitions, OFFERED rather than parsed.
     *
     * <p>{@link #contextFor} parses every resource in every carried package
     * into a model object at registration, and that is what a face costs: 225
     * MB for content that is tens of megabytes of JSON, because a definition's
     * path becomes a String inside a StringType inside an ElementDefinition.
     * Held as records and offered by name, the same face costs 101.
     *
     * <p>So this offers the carried ones the same way. A package's index names
     * every resource in it; what is read before anything asks is three fields
     * out of each file — its type, its canonical, and for a structure its
     * derivation — and the file is closed again. The bytes are parsed when the
     * toolchain reaches for that definition and not before.
     *
     * <p><b>Two things that bite, and both are learned rather than guessed.</b>
     * A structure is offered WITHOUT its version, because a version on the
     * offer sends the toolchain looking through every extension of the core at
     * registration. And nothing resolves from inside a load, because a load
     * runs under an empty cache entry and a definition whose snapshot needs
     * its base would re-enter it without end. Both are the reasons
     * {@link FaceBase.Proxy} is shaped as it is.
     */
    public static SimpleWorkerContext offeredFor(String fhirVersion) {
        try {
            FaceBase.Rows context = FaceBase.assembled(() -> new FaceBase.Rows(fhirVersion));
            java.util.Map<String, String> fileOf = new java.util.HashMap<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (Carried carried : definitionPackages(fhirVersion)) {
                for (NpmPackage.PackageResourceInformation indexed
                        : indexed(carried, OFFERED_TYPES)) {
                    String type;
                    String url;
                    String version;
                    String derivation;
                    try (java.io.InputStream in = read(indexed)) {
                        org.hl7.fhir.utilities.json.model.JsonObject json =
                                org.hl7.fhir.utilities.json.parser.JsonParser.parseObject(in);
                        type = json.asString("resourceType");
                        url = json.asString("url");
                        version = json.asString("version");
                        derivation = json.asString("derivation");
                    }
                    if (type == null || url == null || !seen.add(type + "|" + url)) {
                        continue;
                    }
                    fileOf.put(type + "|" + url, indexed.getFilename());
                    context.register(new FaceBase.Proxy(type, url, url, version, derivation,
                            (askedType, askedUrl) -> bytesOf(fileOf, askedType, askedUrl),
                            context), context.packageInfo);
                }
            }
            return context;
        } catch (IOException e) {
            throw new UncheckedIOException(
                    "cannot offer the definitions carried for " + fhirVersion, e);
        }
    }

    /** What the toolchain is offered: the definitional types and nothing else. */
    private static final String[] OFFERED_TYPES = {
        "StructureDefinition", "SearchParameter", "ValueSet", "CodeSystem",
        "ConceptMap", "NamingSystem", "OperationDefinition", "CompartmentDefinition",
        "StructureMap", "CapabilityStatement",
    };

    /** One definition's bytes, read when the toolchain finally asks for it. */
    private static byte[] bytesOf(java.util.Map<String, String> fileOf, String type, String url) {
        String file = fileOf.get(type + "|" + url);
        if (file == null) {
            throw new IllegalStateException(
                    "offered " + type + " " + url + " and then could not find it");
        }
        try (java.io.InputStream in =
                org.hl7.fhir.utilities.filesystem.ManagedFileAccess.inStream(file)) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        }
    }

    public static SimpleWorkerContext contextFor(String fhirVersion) {
        // The terminology packages are carried but NOT loaded: 40-50% of this
        // build was parsing them into heap, and the concepts they carry are
        // tenant data now — imported into each tenant's store once and
        // consulted there by validation. What the context keeps is
        // the version's own definitions: structures, search parameters, and
        // the code systems the core package itself carries.
        List<Carried> packages = forVersion(fhirVersion).stream()
                .filter(c -> !c.name().startsWith("hl7.terminology"))
                .toList();
        try {
            SimpleWorkerContext context = null;
            for (Carried carried : packages) {
                NpmPackage npm = NpmPackage.fromPackage(open(carried));
                if (context == null) {
                    context = FaceBase.assembled(() -> new SimpleWorkerContext.SimpleWorkerContextBuilder()
                            .withAllowLoadingDuplicates(true)
                            .fromPackage(npm, new WithoutNarrative(
                                    ValidatorUtils.loaderForVersion(npm.fhirVersion())), true));
                } else {
                    context.loadFromPackage(npm, new WithoutNarrative(
                            ValidatorUtils.loaderForVersion(npm.fhirVersion())));
                }
            }
            return context;
        } catch (IOException e) {
            throw new UncheckedIOException(
                    "cannot read the definitions carried for " + fhirVersion, e);
        }
    }

    private static final java.util.Map<String, NpmPackage> EXTRACTED =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The package on disk, extracted once and opened by its index — so that
     * listing what it carries, or reading one definition from it, costs
     * neither the whole archive in memory nor a parse of anything else in
     * it. The archive read into memory was tens of megabytes per version
     * held for the life of the process, and the only reason to hold it was
     * that nothing had put it on disk.
     *
     * <p>Once, in a place named by the package rather than by the process:
     * a fresh temporary directory per process was two hundred megabytes a
     * boot that nothing removed, and a day of test runs filled a disk. A
     * package is immutable under its id, so an extraction that finished is
     * reused by every later process; one that did not finish — no marker —
     * is done again. Processes extracting the same package at once take a
     * lock on it, so neither reads the other's half.
     */
    static NpmPackage packageOf(Carried carried) {
        return EXTRACTED.computeIfAbsent(carried.id(), id -> {
            try {
                java.nio.file.Path dir = extractionRoot().resolve(id.replace('#', '-'));
                java.nio.file.Files.createDirectories(dir.getParent());
                try (java.nio.channels.FileChannel lock = java.nio.channels.FileChannel.open(
                        dir.getParent().resolve(dir.getFileName() + ".lock"),
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
                     java.nio.channels.FileLock held = lock.lock()) {
                    java.nio.file.Path marker = dir.resolve(".dbo-complete");
                    if (!java.nio.file.Files.exists(marker)) {
                        removeTree(dir);
                        NpmPackage npm = NpmPackage.extractFromTgz(open(carried), id, dir.toString(), false);
                        java.nio.file.Files.writeString(marker, carried.version());
                        return npm;
                    }
                }
                return NpmPackage.fromFolderMinimal(dir.toString());
            } catch (IOException e) {
                throw new UncheckedIOException("cannot extract " + id, e);
            }
        });
    }

    /** Where extracted packages live: under the process's temporary directory, by package. */
    static java.nio.file.Path extractionRoot() {
        return java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "dbo-definitions");
    }

    private static void removeTree(java.nio.file.Path dir) throws IOException {
        if (!java.nio.file.Files.exists(dir)) {
            return;
        }
        try (var walk = java.nio.file.Files.walk(dir)) {
            for (java.nio.file.Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                java.nio.file.Files.deleteIfExists(p);
            }
        }
    }

    /**
     * What the package carries of the given types, from its index — an
     * extracted package is opened by its index alone, and knows nothing of
     * its files until one is asked for by name.
     */
    static List<NpmPackage.PackageResourceInformation> indexed(Carried carried, String... types) {
        try {
            // The package folder only. A package carries side folders too —
            // examples, other renderings — and their index lists definitions
            // just the same; three of the r4 core's are built on bases the
            // package does not carry, and a root that took them refused its
            // own packages as inconsistent. What the toolchain loads is the
            // package folder, and so is this.
            // By filename: the index is written in the order the filesystem
            // listed the folder, which is no order at all.
            List<NpmPackage.PackageResourceInformation> out = new ArrayList<>();
            for (NpmPackage.PackageResourceInformation indexed
                    : packageOf(carried).listIndexedResources(types)) {
                java.nio.file.Path file = java.nio.file.Path.of(indexed.getFilename());
                if (file.getParent() != null && "package".equals(file.getParent().getFileName().toString())) {
                    out.add(indexed);
                }
            }
            out.sort(java.util.Comparator.comparing(NpmPackage.PackageResourceInformation::getFilename));
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list " + carried.id(), e);
        }
    }

    /**
     * The specification ships a few search parameters as examples of the
     * type — {@code example-reference} declares a second {@code subject} on
     * Condition, aimed at Organization — and they are in the package beside
     * the real ones. The toolchain skips the example by name when it loads
     * a package; so does this, for the same reason: which of two
     * definitions of a code wins must not depend on the order files come
     * out of an archive.
     */
    static boolean isSpecificationExample(String url) {
        return url != null && url.startsWith("http://hl7.org/fhir/SearchParameter/example");
    }

    /** One indexed definition's bytes, read from the extracted package. */
    static InputStream read(NpmPackage.PackageResourceInformation indexed) {
        try {
            return org.hl7.fhir.utilities.filesystem.ManagedFileAccess.inStream(indexed.getFilename());
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + indexed.getFilename(), e);
        }
    }

    /** The version's definition packages, terminology aside: the core, and what it tools with. */
    static List<Carried> definitionPackages(String fhirVersion) {
        return forVersion(fhirVersion).stream()
                .filter(c -> !c.name().startsWith("hl7.terminology"))
                .toList();
    }

    /**
     * The FHIR version the core package declares — what a loaded context
     * would answer as its version, read from the package alone.
     */
    static String fhirVersionOf(String code) {
        return packageOf(definitionPackages(code).get(0)).fhirVersion();
    }

    /**
     * The package's bytes, from this bundle's own classpath and nowhere else.
     *
     * <p><b>Indexed and absent is a node, not a defect.</b> The index says
     * which versions this runtime serves and travels with the face; the
     * packages travel as a fragment beside it, installed where something has
     * to build a worker context out of them. A serving node does not install
     * it, and then it cannot populate a context whatever classes it holds —
     * which is the property, and the reason this refuses by name instead of
     * looking like a half-assembled bundle.
     */
    static InputStream open(Carried carried) {
        InputStream bytes = CarriedDefinitions.class
                .getResourceAsStream("/definitions/" + carried.file());
        if (bytes == null) {
            throw new PackagesNotInstalled(carried);
        }
        return bytes;
    }

    /**
     * Something asked this node to read a definition package and it holds
     * none.
     *
     * <p>Every tenant that takes its face from records reaches none of this:
     * the rows are already there, and what judges a write reads them. What
     * arrives here is a tenant that has to build its face out of the
     * specification — a face root, or one holding no version as records — on
     * a node that was not given the specification to build it from.
     */
    public static class PackagesNotInstalled extends IllegalStateException {
        public PackagesNotInstalled(Carried carried) {
            super(carried.id() + " is indexed and not installed on this node. The definition "
                    + "packages are a fragment of this face and this node does not carry them, "
                    + "so it cannot build a worker context for " + carried.fhirVersion() + ". A "
                    + "tenant that takes its face from a face root needs none of this; one that "
                    + "builds its own needs a node with the fragment installed.");
        }
    }

    /** A version whose definitions this bundle does not carry. */
    public static class NotCarried extends IllegalArgumentException {
        public NotCarried(String fhirVersion, Set<String> carried) {
            super("no definitions are carried for '" + fhirVersion + "' — this face carries "
                    + (carried.isEmpty() ? "none" : String.join(", ", carried))
                    + ". Packages are pinned and embedded at build time, never fetched at "
                    + "bring-up, so this is a build to change rather than a download to wait for.");
        }
    }
}
