// Tenant runtime wiring: the mandatory TenantDatabaseProvisioner
// service, the default database-per-tenant implementation, and the manager
// that turns spec files into live tenant service sets. HikariCP rides
// privately in the bundle — the fat-embedding pattern.

plugins {
    id("biz.aQute.bnd.builder")
    id("cloud.jengu.promise")
}

val embedded: Configuration = configurations.create("embedded")
configurations.implementation.get().extendsFrom(embedded)

dependencies {
    // THE PACKAGES, ON A TEST CLASSPATH. They ship as a fragment of the face,
    // which is a container mechanism: a test runs in a plain JVM and finds
    // resources by classpath, so a test that builds a face out of the
    // specification needs them here. One that takes its face from records
    // never opens them and is unaffected by their presence.
    testRuntimeOnly(project(":core:dbo-fhir-packages"))
    api(project(":core:dbo-core"))
    implementation(project(":core:dbo-telemetry"))
    api(project(":core:dbo-fhir-common"))
    implementation(project(":core:dbo-postgres"))
    implementation(project(":core:dbo-fhir-r4"))
    implementation(project(":core:dbo-fhir-r5"))
    implementation(project(":core:dbo-rest"))
    implementation(project(":core:dbo-sync"))
    // The closure a dependent needs from its face, derived from the upstream's
    // own rows. JDK-only itself, so this adds no stack to the tenant bundle.
    implementation(project(":core:dbo-fhir-index"))
    implementation(project(":core:dbo-auth"))
    implementation(project(":core:dbo-maintenance"))
    implementation(project(":core:dbo-pdi"))
    implementation(project(":core:dbo-scim"))
    api(project(":core:dbo-policy"))
    implementation(project(":core:dbo-work"))
    implementation(project(":core:dbo-asking"))
    // The HOST's half of the lane: Lane.inProcess and the surface a
    // tenant mounts it behind. The runner's own half — StepRunner, the
    // activator, the step services — is not installed here and does not join
    // the runtime bundle set; what the tenant uses is the interface it serves.
    implementation(project(":core:dbo-runner"))
    // the door onto the lane over the store's own stream, opened per tenant
    implementation(project(":core:dbo-stream"))
    compileOnly("org.osgi:osgi.core:8.0.0")
    // slf4j-api is SHARED, not embedded: one binding for the whole runtime
    // instead of a private copy per bundle. HikariCP drags it in
    // transitively, so it is excluded from what rides in lib/ rather than
    // shipped and then shadowed by the import that already wires org.slf4j
    // to the shared bundle. The exclusion is on the dependency and not on
    // the configuration: configuration-level excludes are inherited through
    // extendsFrom, and would take slf4j off the compile classpath as well.
    embedded("com.zaxxer:HikariCP:7.1.0") {
        exclude(group = "org.slf4j", module = "slf4j-api")
    }
    // A tenant owner's configuration is read from a git repository at a
    // commit, from git's own objects and never a working tree. Private to this
    // bundle as HikariCP is, and slf4j shared for the same reason.
    embedded("org.eclipse.jgit:org.eclipse.jgit:7.8.0.202609011348-r") {
        exclude(group = "org.slf4j", module = "slf4j-api")
    }
    // A file of secrets written as SOPS writes one: its data key wrapped for
    // the owner's age recipients, and the recipients read from the
    // repository's .sops.yaml. Private to this bundle, as JGit is.
    embedded("com.exceptionfactory.jagged:jagged-x25519:1.0.0")
    embedded("org.snakeyaml:snakeyaml-engine:2.9")
    // the PG driver comes from the DRIVER BUNDLE at runtime — compile-only
    compileOnly("org.postgresql:postgresql:42.7.13")
    compileOnly("org.slf4j:slf4j-api:2.0.18")

    // A test source set for what can be decided without a database: the
    // activator's reading of what a deployment declared. Everything about a
    // live tenant belongs in the harness, against a real store.
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    // The activator names the framework's interface, so reading a class that
    // sits beside it needs the framework's api on the test classpath — which
    // is compileOnly for the bundle itself, because the container provides it.
    testImplementation("org.osgi:osgi.core:8.0.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // @Proving citations only.
    testImplementation(project(":core:dbo-promises"))
}

tasks.test { useJUnitPlatform() }


// bnd COMPUTES Import-Package from the bytecode of this bundle AND of what
// rides in lib/. What stays written by hand is POLICY rather than inventory:
// which packages are private, and which imports may go unresolved. The list
// of packages itself is never written down, so it cannot drift from the code
// the way a hand-kept list does.
tasks.jar {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    // Whose code rides in this jar, and under what terms. A recipient of
    // the artifact has the artifact, not the repository.
    into("META-INF") { from(rootProject.file("THIRD-PARTY.md")) }
    bundle {
        bnd(provider {
            val jars = embedded.resolve().sortedBy { it.name }
            listOf(
                "Bundle-SymbolicName: cloud.jengu.dbo.tenant",
                "Bundle-Activator: cloud.jengu.dbo.tenant.Activator",
                "Bundle-ClassPath: ." + jars.joinToString("") { ",lib/${it.name}" },
                "-includeresource: " + jars.joinToString(",") { "lib/${it.name}=${it.absolutePath}" },
                // Two packages, and the split is load-bearing.
                //
                // `api` is what a host implements against: the lifecycle
                // listener, the observer, and the facts and changes they are
                // handed. It carries no implementation, so it can be supplied
                // from OUTSIDE the framework and this bundle will wire to it
                // — bnd writes that import by itself, because the
                // implementation package uses it.
                //
                // The implementation package cannot be. Its code IS this
                // bundle, and the bundle reaches HikariCP privately over
                // Bundle-ClassPath; wiring it to somebody else's copy loads
                // the manager from a classloader where the pool is not, and
                // a bring-up that cannot make one fails into the trouble
                // ledger rather than loudly. Measured: twelve minutes and no
                // tenant serving, against forty seconds and all of them.
                "Export-Package: cloud.jengu.dbo.tenant;version=0.1.0"
                    + ",cloud.jengu.dbo.tenant.api;version=0.1.0",
                // The framework delegates java.* to the boot classloader;
                // importing it is noise at best and a resolution failure at
                // worst.
                "-noimportjava: true",
                "Import-Package: " + listOf(
                    // HikariCP is private to this bundle: it rides in lib/
                    // and is reached over Bundle-ClassPath, never imported.
                    "!com.zaxxer.hikari.*",
                    // HikariCP ships adapters for metrics backends, an ORM
                    // and a bytecode library that this runtime does not
                    // carry. Their classes ride along unused; naming them
                    // here is what keeps unused code from becoming a wire
                    // the container has to satisfy.
                    "!com.codahale.metrics.*",
                    "!io.micrometer.*",
                    "!io.dropwizard.*",
                    "!io.prometheus.*",
                    "!org.hibernate.*",
                    "!javassist.*",
                    "!org.jetbrains.annotations.*",
                    // JGit rides privately like HikariCP, and is read only at
                    // a commit on a local path: its transports over HTTP and
                    // its Kerberos and XML paths are never reached, so what
                    // they need may be absent.
                    "!org.eclipse.jgit.*",
                    "!com.googlecode.javaewah.*",
                    "!org.apache.commons.codec.*",
                    // jagged and SnakeYAML Engine ride privately as JGit does.
                    "!com.exceptionfactory.jagged.*",
                    "!org.snakeyaml.engine.*",
                    "sun.net.www.protocol.http;resolution:=optional",
                    "org.ietf.jgss;resolution:=optional",
                    "sun.security.jgss;resolution:=optional",
                    "org.xml.sax;resolution:=optional",
                    "org.xml.sax.helpers;resolution:=optional",
                    // the JDK surfaces a bundle may run without
                    "javax.naming;resolution:=optional",
                    "javax.naming.spi;resolution:=optional",
                    "javax.management;resolution:=optional",
                    "javax.net.ssl;resolution:=optional",
                    "javax.crypto;resolution:=optional",
                    "javax.security.auth;resolution:=optional",
                    // everything else, computed
                    "*",
                ).joinToString(","),
            ).joinToString("\n")
        })
    }
}
