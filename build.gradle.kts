// PkgroveKit root build: shared configuration for every module. Publishable
// modules add the `pkgrovekit.publish` convention below; integration-tests
// deliberately does not (it is never published — HEL-123 §2).
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.dokka) apply false
    // HEL-124 §7: SBOM of the actual resolved dependency graph (CycloneDX)
    alias(libs.plugins.cyclonedx)
    // HEL-234: root-level jacoco supplies the tool classpath for the
    // aggregated report/verification tasks below
    jacoco
    // HEL-234 (owner mandate 2026-08-09): PIT mutation testing — applied per
    // critical module below, `apply false` here only puts it on the classpath
    alias(libs.plugins.pitest) apply false
}

jacoco {
    toolVersion = "0.8.11"
}

// Aggregate SBOM over all publishable modules; runtime vs test scopes are
// distinguished by CycloneDX component scopes in the output.
tasks.cyclonedxBom {
    setIncludeConfigs(listOf("runtimeClasspath"))
    // The IT modules are never published, and integration-tests-quarkus cannot
    // be swept here at all: Quarkus injects its conditional *-dev artifacts
    // only when dev-mode tasks are in the graph, so a bare cyclonedxBom
    // resolution disagrees with the module's lock state and fails the build
    // (observed red on main since 2026-08-15). Skipping matches the
    // "publishable modules" intent this block already documents.
    setSkipProjects(listOf("integration-tests", "integration-tests-quarkus"))
    setProjectType("library")
    setDestination(project.file("build/sbom"))
    setOutputFormat("all")   // JSON + XML
}

// Release-version policy (HEL-123 owner directive): published coordinates and
// documentation use IMMUTABLE releases — never a mutable `-SNAPSHOT`. MAJOR for
// breaking API / major workflow redesign, MINOR for backward-compatible
// downstream enhancements, PATCH for backward-compatible fixes; 0.x is NOT a
// blanket exception for breaking downstream changes. Development builds carry
// commit identity instead (`-Pdev` → `<release>-dev.<shortSha>`), and such
// coordinates are never published (the publish workflow refuses any version
// containing `-SNAPSHOT`/`-dev`).
// 0.3.0 = first release under the Maven-Central-verified namespace com.pkgrove
// (HEL-189). 0.2.0 artifacts remain immutable at com.pkgrove.pkgrovekit in the
// GitLab/GitHub registries; consumers migrate coordinates on upgrade.
val pkgrovekitRelease = "0.7.0"

/** Short commit sha for `-Pdev` local builds; safe fallback if git is absent so
 *  a dev build never fails on version resolution. Only invoked when `-Pdev` is
 *  set, so normal `check`/publish never runs git. */
fun devBuildVersion(): String = try {
    val sha = ProcessBuilder("git", "rev-parse", "--short=8", "HEAD")
        .redirectErrorStream(true).start()
        .inputStream.bufferedReader().readText().trim()
    if (sha.isEmpty()) "$pkgrovekitRelease-dev" else "$pkgrovekitRelease-dev.$sha"
} catch (_: Exception) {
    "$pkgrovekitRelease-dev"
}

allprojects {
    // HEL-189: Maven-Central-verified namespace (owner-verified 2026-08-02).
    // Java package names stay com.pkgrove.pkgrovekit — groupId and code packages
    // are independent, and a source-wide rename would churn every consumer.
    group = "com.pkgrove"
    version = if (project.hasProperty("dev")) devBuildVersion() else pkgrovekitRelease

    repositories {
        mavenCentral()
    }
}

// HEL-235: the BOM is a `java-platform` project — it must NOT receive the
// Kotlin/Java/JaCoCo configuration below (java-platform is incompatible with the
// java plugin) and has its own publication (components["javaPlatform"]).
val bomModule = "pkgrovekit-bom"

configure(subprojects.filter { it.name != bomModule }) {
    apply(plugin = "org.jetbrains.kotlin.jvm")

    // HEL-124 §6: reproducibility — every configuration is locked; dynamic
    // versions (1.+, ranges, changing modules) cannot resolve. Lockfiles are
    // committed and are also the input the CVE scanner reads.
    dependencyLocking {
        lockAllConfigurations()
    }

    // The ONLY correct way to regenerate those lockfiles. Use:
    //
    //     ./gradlew --write-locks resolveAndLockAll
    //
    // and never `--write-locks <some other task>`. `--write-locks` rewrites a
    // lockfile from what the invoked tasks actually RESOLVED, so any
    // configuration the task graph does not touch is silently DROPPED from the
    // lock — not left alone, dropped.
    //
    // That is not hypothetical: regenerating with `--write-locks assemble` (this
    // repo had no lock task, so it was improvised) deleted
    //
    //   org.jetbrains.dokka:javadoc-plugin:1.9.20      =dokkaJavadocPlugin
    //   org.jetbrains.dokka:kotlin-as-java-plugin:1.9.20=dokkaJavadocPlugin
    //   com.soywiz.korlibs.korte:korte-jvm:4.0.10      =dokkaJavadocPlugin
    //
    // because `assemble` never resolves `dokkaJavadocPlugin`. The build stayed
    // green — and `dokkaJavadoc` then failed with a jackson NoSuchMethodError
    // that looks nothing like "your lockfile lost three entries". Since
    // `dokkaJavadocJar` is a PUBLISH artifact (Central requires a javadoc jar),
    // that silently broke releasing.
    //
    // This task resolves every resolvable configuration, so the lock it writes
    // is complete by construction.
    tasks.register("resolveAndLockAll") {
        group = "verification"
        description = "Resolves EVERY configuration so --write-locks rewrites complete lockfiles"
        notCompatibleWithConfigurationCache("filters configurations at execution time")
        doFirst {
            require(gradle.startParameter.isWriteDependencyLocks) {
                "resolveAndLockAll is only meaningful with --write-locks"
            }
        }
        doLast {
            configurations.filter { it.isCanBeResolved }.forEach { it.resolve() }
        }
    }

    // HEL-259: floors for TRANSITIVE dependencies carrying known CVEs.
    //
    // These are not declared anywhere in this build — they arrive through other
    // libraries — so bumping libs.versions.toml cannot reach them. Constraints
    // raise the resolved floor without adding a dependency: a module that never
    // pulls jsoup still does not get jsoup.
    //
    // Each line is a published advisory with a fix, found by scanning the
    // committed lockfiles (the same input the CI scanner reads):
    //
    //   CVE-2025-48924  commons-lang3  3.12.0 -> 3.18.0
    //   CVE-2026-54515  jackson-databind 2.18.8 -> 2.18.9  (also CVE-2026-59889,
    //                   GHSA-mhm7-754m-9p8w — one bump clears all three);
    //                   raised to 2.18.11 by HEL-616 (four HIGH, 2026-09/10)
    //   CVE-2026-64607  httpclient5    5.6.2  -> 5.6.3; CVE-2026-71290 (CRITICAL) -> 5.6.4
    //   CVE-2026-71497  jsoup          1.16.1 -> 1.23.1; CVE-2026-75140 (HIGH) -> 1.23.2
    //
    // All MEDIUM, which is why CI never blocked: security.yml gates at
    // HIGH,CRITICAL and reports the rest non-blocking. That gate is correct and
    // is left alone — this fixes the findings rather than lowering the bar to
    // make them fail, and the full-severity report stays the place they surface.
    //
    // Floors, not pins: `require` lets a consumer or a future transitive raise
    // them further. Revisit when the upstreams move; the lockfiles record what
    // actually resolved.
    // NOT forced into every configuration — tried, and it broke the release.
    //
    // The four coordinates below survive in `dokka*` and `pitest` classpaths,
    // which do not extend `implementation`, so these constraints cannot reach
    // them. The obvious next step is
    // `configurations.configureEach { resolutionStrategy { force(...) } }`,
    // following the plexus-utils precedent in integration-tests-quarkus.
    //
    // That was tried and REVERTED. With the forces in place,
    // `:pkgrovekit-coordination-api:dokkaJavadoc` fails:
    //     'void com.fasterxml.jackson.databind.type.TypeFactory
    //        .<init>(com.fasterxml.jackson.databind.util.LRUMap)'
    // Isolated by removing only the force block: BUILD SUCCESSFUL. Dokka 1.9.20
    // is binary-sensitive to the classpath it was built against, and
    // `dokkaJavadocJar` is a PUBLISH artifact — Central requires a javadoc jar.
    //
    // So the trade is explicit: forcing them trades three MEDIUM advisories in a
    // build tool that is never published, for a release that cannot be cut. The
    // advisories are accepted instead, WITH EVIDENCE:
    //   CVE-2025-48924  commons-lang3    (dokka* + pitest)
    //   CVE-2026-54515 / CVE-2026-59889 / GHSA-mhm7-754m-9p8w
    //                   jackson-databind (dokka* only)
    //   CVE-2026-71497  jsoup            (dokka* only) — superseded 2026-10-13: jsoup is now
    //                   FORCED to 1.23.2 in dokka* (CVE-2026-75140 is HIGH; see the dokka block)
    // Verified per coordinate against every lockfile: outside those
    // configurations they do not appear, so no consumer resolves them. Revisit
    // when Dokka updates — a force here disappears the day it does.

    dependencies {
        constraints {
            add("implementation", "org.apache.commons:commons-lang3") { version { require("3.18.0") } }
            // HEL-616: 2.18.11 clears CVE-2026-89407/89425 (core) and
            // CVE-2026-68497/91776/91777 (databind) on top of the 2.18.9 set.
            add("implementation", "com.fasterxml.jackson.core:jackson-core") { version { require("2.18.11") } }
            add("implementation", "com.fasterxml.jackson.core:jackson-databind") { version { require("2.18.11") } }
            add("implementation", "org.apache.httpcomponents.client5:httpclient5") { version { require("5.6.4") } }   // CVE-2026-71290 (CRITICAL)
            add("implementation", "org.jsoup:jsoup") { version { require("1.23.2") } }   // CVE-2026-75140 (HIGH)
        }
    }


    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(21))
        }
    }

    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging { events("failed", "skipped") }
    }
}

// HEL-170 proof #4: the coordination layer is OPT-IN — standard PkgroveKit
// modules must never leak JTA/Narayana onto a consumer's classpath. This task
// resolves each standard module's runtime classpath and fails the build if a
// coordination-only artifact appears; wired into `check` so CI enforces it.
val standardModules = listOf(
    "pkgrovekit-core", "pkgrovekit-jdbc", "pkgrovekit-jdbi",
    "pkgrovekit-oracle", "pkgrovekit-duckdb", "pkgrovekit-transfer", "pkgrovekit-postgres",
    // HEL-236: the storage modules are opt-in themselves, but they must never
    // carry coordination/framework artifacts either.
    "pkgrovekit-storage-api", "pkgrovekit-storage-s3",
)
val forbiddenCoordinationGroups = listOf(
    "jakarta.transaction", "org.jboss.narayana",
    // HEL-172: framework adapters are opt-in too
    "org.springframework", "io.quarkus", "io.agroal", "com.zaxxer",
)

val assertCoordinationIsolation = tasks.register("assertCoordinationIsolation") {
    description = "Fails if a standard module's runtimeClasspath contains JTA/Narayana (HEL-170)"
    doLast {
        val leaks = standardModules.flatMap { name ->
            val cfg = project(name).configurations.getByName("runtimeClasspath")
            cfg.resolvedConfiguration.resolvedArtifacts
                .filter { a -> forbiddenCoordinationGroups.any { g -> a.moduleVersion.id.group.startsWith(g) } }
                .map { "$name -> ${it.moduleVersion.id}" }
        }
        if (leaks.isNotEmpty()) {
            throw GradleException(
                "Coordination dependencies leaked into standard modules (HEL-170 rule 3):\n" +
                    leaks.joinToString("\n"),
            )
        }
        logger.lifecycle("coordination isolation OK: no JTA/Narayana on ${standardModules.size} standard module classpaths")
    }
}

// every `check` run (and therefore CI) enforces the isolation rule
subprojects {
    tasks.matching { it.name == "check" }.configureEach { dependsOn(assertCoordinationIsolation) }
}

// ---------------------------------------------------------------------------
// HEL-235: architecture enforcement. `assertModuleHierarchy` reads the
// machine-readable allowed graph (gradle/allowed-dependencies.txt) and inspects
// BOTH the DECLARED dependency edges and the RESOLVED runtime classpaths of
// every pkgrovekit module, failing the build on any boundary violation:
//   * an undeclared pkgrovekit->pkgrovekit edge, or one at the wrong scope;
//   * a cycle in the allowed graph;
//   * an adapter depending on another adapter;
//   * a framework (Spring/Quarkus/CDI/MicroProfile/Agroal) reaching core/jdbc/transfer;
//   * jdbi leaking onto a jdbc-only runtime classpath;
//   * jta/narayana on a standard module's runtime classpath;
//   * a JDBC driver leaking transitively (drivers must stay consumer-controlled);
//   * a test-only dependency on any published runtime classpath;
//   * a published-POM (api) edge diverging from the allowed boundary;
//   * the BOM omitting a publishable module.
// Wired into `check` below, so `./gradlew check` (and CI) enforces it.
val hierarchyModules = subprojects.map { it.name }.filter { it.startsWith("pkgrovekit-") }.toSet()
val hierarchyBom = bomModule
val hierarchyAdapters = listOf("pkgrovekit-oracle", "pkgrovekit-duckdb", "pkgrovekit-postgres")
val hierarchyStandardModules = listOf(
    "pkgrovekit-core", "pkgrovekit-jdbc", "pkgrovekit-jdbi",
    "pkgrovekit-oracle", "pkgrovekit-duckdb", "pkgrovekit-transfer", "pkgrovekit-postgres",
    "pkgrovekit-storage-api", "pkgrovekit-storage-s3",
)
val hierarchyFrameworkGroups = listOf(
    "org.springframework", "io.quarkus", "io.agroal",
    "jakarta.enterprise", "org.eclipse.microprofile",
)
val hierarchyDriverGroups = mapOf(
    "pkgrovekit-oracle" to "com.oracle.database.jdbc",
    "pkgrovekit-duckdb" to "org.duckdb",
    "pkgrovekit-postgres" to "org.postgresql",
)
val hierarchyTestGroups = listOf(
    "org.junit", "junit", "org.testcontainers", "org.mockito", "com.h2database",
)

val assertModuleHierarchy = tasks.register("assertModuleHierarchy") {
    group = "verification"
    description = "Enforces the explicit acyclic module hierarchy + minimal transitive deps (HEL-235)"
    val allowedFile = rootProject.file("gradle/allowed-dependencies.txt")
    inputs.file(allowedFile)
    doLast {
        val violations = mutableListOf<String>()

        // 1) parse the machine-readable allowed graph
        val edgeRe = Regex("""^\s*(\S+)\s*->\s*(\S+)\s*\((\w+)\)\s*$""")
        val allowed = linkedMapOf<String, LinkedHashMap<String, String>>()
        allowedFile.readLines().forEach { raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEach
            val m = edgeRe.matchEntire(line)
                ?: throw GradleException("allowed-dependencies.txt: cannot parse line: '$raw'")
            val (from, to, scope) = m.destructured
            require(scope == "api" || scope == "implementation") {
                "allowed-dependencies.txt: scope must be api|implementation, got '$scope' in '$raw'"
            }
            if (from !in hierarchyModules) violations += "allowed graph names unknown module '$from'"
            if (to !in hierarchyModules) violations += "allowed graph names unknown dependency '$to'"
            allowed.getOrPut(from) { linkedMapOf() }[to] = scope
        }

        // 2) cycle detection over the allowed graph (0=unseen,1=on-stack,2=done)
        val color = mutableMapOf<String, Int>()
        fun visit(n: String, stack: List<String>) {
            color[n] = 1
            for (d in allowed[n]?.keys.orEmpty()) {
                when (color[d]) {
                    1 -> violations += "CYCLE in allowed graph: ${(stack + n + d).joinToString(" -> ")}"
                    2 -> {}
                    else -> visit(d, stack + n)
                }
            }
            color[n] = 2
        }
        allowed.keys.forEach { if (color[it] != 2) visit(it, emptyList()) }

        // helpers over the REAL Gradle model
        fun projectDeps(module: String, config: String): List<String> =
            project(module).configurations.findByName(config)
                ?.dependencies
                ?.filterIsInstance<org.gradle.api.artifacts.ProjectDependency>()
                ?.map { it.name }
                ?.filter { it.startsWith("pkgrovekit-") }
                ?: emptyList()
        fun runtimeArtifacts(module: String): List<org.gradle.api.artifacts.ModuleVersionIdentifier> =
            project(module).configurations.findByName("runtimeClasspath")
                ?.resolvedConfiguration?.resolvedArtifacts?.map { it.moduleVersion.id }
                ?: emptyList()

        // 3) declared-edge + scope check (this is also the published-POM check:
        //    api edges become POM compile deps, so a POM cannot diverge from
        //    the allowed boundary without failing here)
        for (module in hierarchyModules.filter { it != hierarchyBom }) {
            val apiDeps = projectDeps(module, "api").toSet()
            val implDeps = (projectDeps(module, "implementation") +
                projectDeps(module, "compileOnly") +
                projectDeps(module, "runtimeOnly")).toSet()
            val allow = allowed[module].orEmpty()
            apiDeps.forEach { d ->
                when (allow[d]) {
                    null -> violations += "UNDECLARED EDGE: $module -> $d (api) is not in the allowed graph"
                    "api" -> {}
                    else -> violations += "SCOPE: $module -> $d declared 'api' but allowed graph says '${allow[d]}'"
                }
            }
            implDeps.forEach { d ->
                when (allow[d]) {
                    null -> violations += "UNDECLARED EDGE: $module -> $d (implementation) is not in the allowed graph"
                    "implementation" -> {}
                    else -> violations += "SCOPE: $module -> $d declared non-api but allowed graph says '${allow[d]}'"
                }
            }
            // every allowed edge must actually exist (stale allow-list / POM drift)
            allow.forEach { (d, scope) ->
                val declared = if (scope == "api") d in apiDeps else d in implDeps
                if (!declared) violations +=
                    "MISSING EDGE: allowed '$module -> $d ($scope)' is not declared (stale allow-list?)"
            }
        }

        // 4) framework leak into the driver-free spine (+ the storage modules —
        //    HEL-236: they are framework-free like the spine)
        for (module in listOf("pkgrovekit-core", "pkgrovekit-jdbc", "pkgrovekit-transfer",
                              "pkgrovekit-storage-api", "pkgrovekit-storage-s3")) {
            runtimeArtifacts(module)
                .filter { id -> hierarchyFrameworkGroups.any { id.group.startsWith(it) } }
                .forEach { violations += "FRAMEWORK LEAK: $module runtime carries ${it.group}:${it.name}" }
        }

        // 5) jdbi leak onto a jdbc-only runtime classpath
        runtimeArtifacts("pkgrovekit-jdbc")
            .filter { it.group.startsWith("org.jdbi") }
            .forEach { violations += "JDBI LEAK: pkgrovekit-jdbc runtime carries ${it.group}:${it.name}" }

        // 6) jta/narayana on a standard module's runtime classpath
        for (module in hierarchyStandardModules) {
            runtimeArtifacts(module)
                .filter { it.group.startsWith("jakarta.transaction") || it.group.startsWith("org.jboss.narayana") }
                .forEach { violations += "COORDINATION LEAK: $module runtime carries ${it.group}:${it.name}" }
        }

        // 7) adapter -> adapter dependency (via resolved project artifacts)
        for (adapter in hierarchyAdapters) {
            val others = hierarchyAdapters.filter { it != adapter }.toSet()
            runtimeArtifacts(adapter)
                .filter { it.group == "com.pkgrove" && it.name in others }
                .forEach { violations += "ADAPTER->ADAPTER: $adapter runtime carries ${it.name}" }
        }

        // 8) JDBC driver leaking transitively (drivers are consumer-controlled)
        hierarchyDriverGroups.forEach { (module, driverGroup) ->
            runtimeArtifacts(module)
                .filter { it.group.startsWith(driverGroup) }
                .forEach { violations += "DRIVER LEAK: $module runtime carries the driver ${it.group}:${it.name} (must be compileOnly/consumer-provided)" }
        }

        // 9) test-only dependency on a PUBLISHED runtime classpath
        for (module in hierarchyModules.filter { it != hierarchyBom }) {
            runtimeArtifacts(module)
                .filter { id -> hierarchyTestGroups.any { id.group == it || id.group.startsWith("$it.") } }
                .forEach { violations += "TEST DEP ON RUNTIME: $module runtime carries test-only ${it.group}:${it.name}" }
        }

        // 10.5) HEL-236: AWS SDK containment — storage-s3 is the ONLY module
        //     allowed to carry software.amazon.awssdk (or any MinIO SDK) at
        //     runtime. A database-only consumer must never resolve S3 bits.
        for (module in hierarchyModules.filter { it != hierarchyBom && it != "pkgrovekit-storage-s3" }) {
            runtimeArtifacts(module)
                .filter { it.group.startsWith("software.amazon.awssdk") || it.group.startsWith("io.minio") }
                .forEach { violations += "STORAGE LEAK: $module runtime carries ${it.group}:${it.name}" }
        }

        // 10) BOM completeness — every publishable module (except the BOM) is pinned
        val bomEntries = project(hierarchyBom).configurations.findByName("api")
            ?.dependencyConstraints?.map { it.name }?.toSet().orEmpty()
        (hierarchyModules - hierarchyBom).forEach { module ->
            if (module !in bomEntries)
                violations += "BOM GAP: publishable module $module is missing from pkgrovekit-bom constraints"
        }

        if (violations.isNotEmpty()) {
            throw GradleException(
                "Module-hierarchy violations (HEL-235) — ${violations.size} problem(s):\n" +
                    violations.joinToString("\n") { "  - $it" } +
                    "\n\nThe allowed graph is gradle/allowed-dependencies.txt. Fix the boundary, " +
                    "or (with justification) update the allow-list.",
            )
        }
        logger.lifecycle(
            "module hierarchy OK: ${allowed.values.sumOf { it.size }} allowed edges verified across " +
                "${hierarchyModules.size - 1} modules; no undeclared edges, cycles, adapter/framework/" +
                "driver/test leaks, or BOM gaps.",
        )
    }
}

// architecture enforcement rides `check` (and therefore CI)
subprojects {
    tasks.matching { it.name == "check" }.configureEach { dependsOn(assertModuleHierarchy) }
}

// ---------------------------------------------------------------------------
// HEL-234: coverage is ENFORCED, not just reported. Every production module
// runs under JaCoCo and its `check` FAILS below the thresholds. Gates:
//   - critical modules (jdbc, transfer, jta, coordination-api): 85% line / 75% branch
//   - every other production module: 80% line / 70% branch
// Ratchet policy (HEL-234): when a module's measured baseline exceeds its
// gate, RAISE the gate — never lower one to match a regression (that needs an
// explicit owner-approved exception). Tool version is pinned so local and CI
// runs measure with the same engine (0.8.11 = the Gradle 8.7 default).
// The integration-test modules are measurement PRODUCERS only; their exec data
// feeds the aggregated report below, and their own classes are never gated.
// HEL-602 gave integration-tests-quarkus a src/main (the sample operation app
// the live-Arc proof wires up), so "no main sources" is no longer true of it —
// but it is still not a production module: `productionModules` selects on the
// `pkgrovekit-` prefix, so neither the per-module gate nor the aggregated
// report's classDirectories ever include test scaffolding.
val productionModules = subprojects.filter { it.name.startsWith("pkgrovekit-") && it.name != bomModule }
val criticalCoverageModules = setOf(
    "pkgrovekit-jdbc", "pkgrovekit-transfer", "pkgrovekit-jta", "pkgrovekit-coordination-api",
)

configure(productionModules) {
    apply(plugin = "jacoco")
    extensions.configure<JacocoPluginExtension> {
        toolVersion = "0.8.11"
    }
    tasks.named<JacocoReport>("jacocoTestReport") {
        dependsOn(tasks.named("test"))
        reports {
            xml.required.set(true)   // machine-readable for CI/badges
            html.required.set(true)  // human-readable artifact
        }
    }
    val minLine = if (name in criticalCoverageModules) "0.85" else "0.80"
    val minBranch = if (name in criticalCoverageModules) "0.75" else "0.70"
    tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
        dependsOn(tasks.named("test"))
        violationRules {
            rule {
                limit {
                    counter = "LINE"
                    value = "COVEREDRATIO"
                    minimum = minLine.toBigDecimal()
                }
            }
            rule {
                limit {
                    counter = "BRANCH"
                    value = "COVEREDRATIO"
                    minimum = minBranch.toBigDecimal()
                }
            }
        }
    }
    // the gate rides `check`, so plain `./gradlew check` (and therefore CI)
    // cannot pass with under-covered production code
    tasks.named("check") {
        dependsOn("jacocoTestReport", "jacocoTestCoverageVerification")
    }
}

// HEL-234: repository-wide merged coverage (report + enforced floor).
// Merges every exec file present under any module — unit runs always, plus
// integration/testcontainer exec data when those suites have run — over the
// production-module class dirs. Repo gates: 80% line / 70% branch.
val jacocoAggregatedReport = tasks.register<JacocoReport>("jacocoAggregatedReport") {
    group = "verification"
    description = "Merged line/branch coverage report over all production modules (HEL-234)"
    productionModules.forEach { dependsOn("${it.path}:test") }
    executionData(fileTree(rootDir) { include("*/build/jacoco/*.exec") })
    classDirectories.setFrom(productionModules.map { it.layout.buildDirectory.dir("classes/kotlin/main") })
    sourceDirectories.setFrom(productionModules.map { it.file("src/main/kotlin") })
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}

val jacocoAggregatedVerification = tasks.register<JacocoCoverageVerification>("jacocoAggregatedVerification") {
    group = "verification"
    description = "FAILS the build if repository-wide coverage drops below 80% line / 70% branch (HEL-234)"
    productionModules.forEach { dependsOn("${it.path}:test") }
    executionData(fileTree(rootDir) { include("*/build/jacoco/*.exec") })
    classDirectories.setFrom(productionModules.map { it.layout.buildDirectory.dir("classes/kotlin/main") })
    sourceDirectories.setFrom(productionModules.map { it.file("src/main/kotlin") })
    violationRules {
        rule {
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = "0.80".toBigDecimal()
            }
        }
        rule {
            limit {
                counter = "BRANCH"
                value = "COVEREDRATIO"
                minimum = "0.70".toBigDecimal()
            }
        }
    }
}

// ---------------------------------------------------------------------------
// HEL-234 (owner mandate 2026-08-09): CHANGED-CODE coverage gate. The absolute
// module floors above can hide an under-tested change inside an already-well-
// covered module — this gate computes coverage ON THE LINES THE CHANGE TOUCHED
// and fails below 80%. Base ref comes from -PdiffCoverageBase (CI passes the
// PR base branch / previous SHA); default origin/main, resolved through
// merge-base so a moved base branch never inflates the diff. Only lines JaCoCo
// reports as coverable count (comments/blank lines don't distort the ratio);
// a diff with no coverable production lines passes vacuously — docs/test-only
// changes must not be blocked. Wired as a merge-blocking job in BOTH CIs
// (.github/workflows/ci.yml `check`, .gitlab-ci.yml `diff-coverage`).
val diffCoverageMinimum = "0.80"

val jacocoDiffCoverageCheck = tasks.register("jacocoDiffCoverageCheck") {
    group = "verification"
    description = "FAILS if coverage on changed production lines is below $diffCoverageMinimum (HEL-234)"
    dependsOn(jacocoAggregatedReport)
    doLast {
        fun git(vararg args: String): Pair<Int, String> {
            val p = ProcessBuilder(listOf("git") + args).directory(rootDir)
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            return p.waitFor() to out.trim()
        }
        val requested = (findProperty("diffCoverageBase") as String?) ?: "origin/main"
        val base = git("merge-base", requested, "HEAD").let { (code, out) ->
            if (code == 0) out else {
                logger.warn("diff-coverage: cannot resolve merge-base($requested, HEAD): $out — falling back to HEAD~1")
                git("rev-parse", "HEAD~1").let { (c2, o2) ->
                    if (c2 == 0) o2
                    else throw GradleException("diff-coverage: no usable base ref ('$requested' nor HEAD~1)")
                }
            }
        }
        // 1) changed production Kotlin lines: path -> added/modified line numbers
        val (dc, diff) = git("diff", "--unified=0", "--no-color", base, "HEAD", "--", "*/src/main/kotlin/*.kt")
        if (dc != 0) throw GradleException("diff-coverage: git diff failed:\n$diff")
        val changed = linkedMapOf<String, MutableSet<Int>>()
        var current: String? = null
        val hunkRe = Regex("""^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@""")
        diff.lineSequence().forEach { line ->
            when {
                line.startsWith("+++ b/") -> current = line.removePrefix("+++ b/")
                line.startsWith("+++ ") -> current = null   // deleted file ("+++ /dev/null")
                else -> hunkRe.find(line)?.let { m ->
                    val start = m.groupValues[1].toInt()
                    val count = m.groupValues[2].ifEmpty { "1" }.toInt()
                    if (count > 0) current?.let { f ->
                        changed.getOrPut(f) { linkedSetOf() }.addAll(start until start + count)
                    }
                }
            }
        }
        if (changed.isEmpty()) {
            logger.lifecycle("diff-coverage OK: no production Kotlin lines changed vs $requested ($base)")
            return@doLast
        }
        // 2) coverage of exactly those lines, from the aggregated JaCoCo XML
        val xmlFile = jacocoAggregatedReport.get().reports.xml.outputLocation.get().asFile
        val dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            // the JaCoCo report carries a DOCTYPE; never fetch the external DTD
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        }
        val doc = dbf.newDocumentBuilder().parse(xmlFile)
        val lineCoverage = mutableMapOf<String, MutableMap<Int, Boolean>>()   // "pkg/File.kt" -> line -> covered
        val packages = doc.getElementsByTagName("package")
        for (i in 0 until packages.length) {
            val pkg = packages.item(i) as org.w3c.dom.Element
            val files = pkg.getElementsByTagName("sourcefile")
            for (j in 0 until files.length) {
                val sf = files.item(j) as org.w3c.dom.Element
                val map = lineCoverage.getOrPut("${pkg.getAttribute("name")}/${sf.getAttribute("name")}") { mutableMapOf() }
                val lines = sf.getElementsByTagName("line")
                for (k in 0 until lines.length) {
                    val ln = lines.item(k) as org.w3c.dom.Element
                    val nr = ln.getAttribute("nr").toInt()
                    val covered = ln.getAttribute("ci").toInt() > 0
                    map[nr] = (map[nr] ?: false) || covered
                }
            }
        }
        var coverable = 0
        var covered = 0
        val uncoveredDetail = mutableListOf<String>()
        changed.forEach { (path, lines) ->
            val key = path.substringAfter("src/main/kotlin/")
            val fileLines = lineCoverage[key] ?: return@forEach   // not in the report (no production class)
            lines.sorted().forEach { nr ->
                fileLines[nr]?.let { isCovered ->
                    coverable++
                    if (isCovered) covered++ else uncoveredDetail += "$path:$nr"
                }
            }
        }
        if (coverable == 0) {
            logger.lifecycle("diff-coverage OK: changed lines contain no coverable code (${changed.size} file(s) touched)")
            return@doLast
        }
        val min = ((findProperty("diffCoverageMin") as String?) ?: diffCoverageMinimum).toDouble()
        val ratio = covered.toDouble() / coverable
        val pct = String.format("%.1f%%", ratio * 100)
        val minPct = String.format("%.0f%%", min * 100)
        if (ratio < min) {
            throw GradleException(
                "CHANGED-CODE COVERAGE GATE FAILED (HEL-234): $covered/$coverable changed coverable lines covered " +
                    "($pct < $minPct). Uncovered changed lines:\n" +
                    uncoveredDetail.joinToString("\n") { "  - $it" } +
                    "\nBase: $requested ($base). Cover the changed lines (or split unrelated churn out of the change).",
            )
        }
        logger.lifecycle("diff-coverage OK: $covered/$coverable changed coverable lines covered ($pct >= $minPct) vs $requested ($base)")
    }
}

// ---------------------------------------------------------------------------
// HEL-234 (owner mandate 2026-08-09): MUTATION testing. Line coverage proves
// execution, not assertion strength — PIT mutates the critical modules'
// bytecode and FAILS the build when too many mutants survive the suite.
// Thresholds are ratchets like the coverage gates: set just under the measured
// baseline (2026-08-09, pitest 1.15.8 + junit5 plugin 1.2.1 — see
// docs/release-evidence.md), raise as the suite improves, never lower without
// an owner-approved exception. Runtime is prohibitive per-PR, so CI runs the
// gate in the scheduled tier (.gitlab-ci.yml `mutation`), where a threshold
// violation HARD-FAILS the job. Local: ./gradlew mutationTest
val mutationThresholds = mapOf(   // module -> minimum % of mutants killed
    "pkgrovekit-jdbc" to 60,
    "pkgrovekit-transfer" to 60,
    "pkgrovekit-coordination-api" to 70,
    "pkgrovekit-jta" to 70,
)

configure(subprojects.filter { it.name in mutationThresholds.keys }) {
    apply(plugin = "info.solidsoft.pitest")
    extensions.configure<info.solidsoft.gradle.pitest.PitestPluginExtension> {
        pitestVersion.set("1.15.8")
        junit5PluginVersion.set("1.2.1")
        targetClasses.set(setOf("com.pkgrove.pkgrovekit.*"))
        threads.set(4)
        outputFormats.set(setOf("XML", "HTML"))
        timestampedReports.set(false)   // stable report path => retainable CI artifact
        exportLineCoverage.set(true)
        avoidCallsTo.set(setOf("kotlin.jvm.internal"))   // Kotlin intrinsics = junk mutants
        mutationThreshold.set(mutationThresholds.getValue(name))
    }
    // HEL-234: PitestTask is a JavaExec that forks the GRADLE JVM, not the
    // build toolchain — on a JDK-17 host the minion cannot load our JVM-21
    // bytecode and PIT reports 0% coverage / "Ran 0 tests" instead of failing
    // loudly (observed live 2026-08-09). Pin the launcher to the same 21
    // toolchain the code is compiled with so the gate measures the suite, not
    // whichever JVM launched Gradle.
    // Resolve the launcher HERE, where `this` is the Project. Inside
    // configureEach the receiver is the Task, whose extension container holds
    // only ExtraPropertiesExtension — so looking the service up in there fails
    // task creation outright ("Extension of type 'JavaToolchainService' does
    // not exist"), which is how this gate never actually ran.
    val pitLauncher = extensions.getByType<JavaToolchainService>().launcherFor {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    tasks.withType<info.solidsoft.gradle.pitest.PitestTask>().configureEach {
        javaLauncher.set(pitLauncher)
    }
    // HEL-124 flow: a cheap task that resolves the PIT tool classpath so
    // dependency locking (--write-locks) and the GitLab-generated verification
    // metadata cover it without running a full mutation analysis.
    tasks.register("resolvePitestClasspath") {
        description = "Resolves the PIT tool classpath for lockfiles/verification metadata (HEL-234)"
        doLast { configurations.getByName("pitest").resolve() }
    }
}

// one entry point for the scheduled CI tier and local runs
tasks.register("mutationTest") {
    group = "verification"
    description = "PIT mutation gates on the critical modules (HEL-234; thresholds fail the build)"
    mutationThresholds.keys.forEach { dependsOn(":$it:pitest") }
}

/** Publishable-module convention: sources + Dokka-javadoc jars, maven-publish
 *  to GitHub Packages (credentials from the Actions environment only). */
configure(subprojects.filter { it.name.startsWith("pkgrovekit-") }) {
    apply(plugin = "maven-publish")
    // HEL-189: PGP signing for Maven Central. Gradle-core plugin (no new
    // dependency → passes the supply-chain gate). GATED: only signs when an
    // in-memory key is provided via env, so GitHub-Packages / GitLab / local
    // publishes keep working unsigned. Central requires signed artifacts.
    apply(plugin = "signing")

    // HEL-235: the BOM is a `java-platform` — it has no sources/Dokka/Java
    // component; its publication comes from components["javaPlatform"]. Every
    // other module is a normal Kotlin/Java library. Apply java-platform here (at
    // root-config time) so its software component exists when the publication is
    // created below; the BOM's own build file only adds the constraints.
    val isBom = name == bomModule
    if (isBom) apply(plugin = "java-platform")
    val dokkaJavadocJar = if (!isBom) {
        apply(plugin = "org.jetbrains.dokka")
        // HEL-124: Dokka 1.9.x transitively pins jackson-databind 2.12.x, which
        // carries HIGH/CRITICAL advisories. It is BUILD TOOLING (never on a
        // consumer classpath), but the policy prefers an upgrade over an
        // exception — force the fixed line on the dokka configurations only.
        // HEL-616 (2026-10-04): the 2.18.8 line gained four HIGH advisories
        // (CVE-2026-89407/89425 jackson-core, CVE-2026-68497/91776/91777
        // jackson-databind) and Dokka's FreeMarker 2.3.32 a CRITICAL
        // (CVE-2026-84939); all three coordinates resolve ONLY in dokka*
        // configurations, so the same dokka-scoped force is the whole fix.
        configurations.matching { it.name.startsWith("dokka") }.configureEach {
            resolutionStrategy {
                force("com.fasterxml.jackson.core:jackson-core:2.18.11")
                force("com.fasterxml.jackson.core:jackson-databind:2.18.11")
                force("org.freemarker:freemarker:2.3.35")
                // 2026-10-13: Dokka's jsoup 1.16.1 gained a HIGH (CVE-2026-75140, DoS on deeply
                // nested XML; fixed 1.23.2) — the first HIGH in a dokka* configuration, so the
                // "accepted, build-tooling only" note above no longer holds for jsoup. Same
                // dokka-scoped force; dokkaJavadoc proven on the forced classpath by the relock.
                force("org.jsoup:jsoup:1.23.2")
            }
        }
        // HEL-616: the dokka* configurations resolve only when a dokka task
        // EXECUTES, so `dependencies --write-locks` never refreshes their lock
        // entries, and the Html/Gfm/Jekyll variants cannot execute at all on the
        // forced classpath (Dokka 1.9.20's HTML plugin is compiled against
        // `TypeFactory.<init>(LRUMap)`, gone after jackson 2.18.8). Nothing in
        // this build runs those variants — `dokkaJavadocJar` is the only
        // published artifact — but their lock entries are what the CVE gate
        // scans. This task resolves every dokka* configuration without running
        // Dokka, so `./gradlew --write-locks resolveDokkaLocks` relocks them.
        tasks.register("resolveDokkaLocks") {
            group = "verification"
            description = "Resolve every dokka* configuration so --write-locks can refresh their lock entries (HEL-616)"
            notCompatibleWithConfigurationCache("resolves configurations at execution time")
            doLast {
                configurations.matching { it.name.startsWith("dokka") && it.isCanBeResolved }
                    .forEach { it.resolve() }
            }
        }
        extensions.configure<JavaPluginExtension> {
            withSourcesJar()
        }
        tasks.register<Jar>("dokkaJavadocJar") {
            dependsOn(tasks.named("dokkaJavadoc"))
            from(tasks.named("dokkaJavadoc"))
            archiveClassifier.set("javadoc")
        }
    } else {
        null
    }

    extensions.configure<PublishingExtension> {
        publications {
            create<MavenPublication>("maven") {
                if (isBom) {
                    from(components["javaPlatform"])
                } else {
                    from(components["java"])
                    artifact(dokkaJavadocJar!!)
                }
                pom {
                    name.set(project.name)
                    description.set("PkgroveKit — reusable Kotlin data library: " +
                                    "dynamic JDBC/JDBI data access and bidirectional batch transfer")
                    url.set("https://github.com/RobertWell/pkgrove")
                    // HEL-189 Maven Central metadata. developers/scm/issueManagement
                    // complete. License decided by the owner: MIT (2026-08).
                    // Default emits MIT on every published artifact; overridable
                    // via -Ppkgrovekit.license.name/.url. Central REQUIRES it — see
                    // docs/RELEASING.md.
                    val licName = (findProperty("pkgrovekit.license.name") as String?) ?: "MIT License"
                    val licUrl = (findProperty("pkgrovekit.license.url") as String?) ?: "https://opensource.org/license/mit"
                    licenses {
                        license {
                            name.set(licName)
                            url.set(licUrl)
                            distribution.set("repo")
                        }
                    }
                    developers {
                        developer {
                            id.set("RobertWell")
                            name.set("RobertWell")
                            url.set("https://github.com/RobertWell")
                        }
                    }
                    scm {
                        connection.set("scm:git:https://github.com/RobertWell/pkgrove.git")
                        developerConnection.set("scm:git:ssh://git@github.com/RobertWell/pkgrove.git")
                        url.set("https://github.com/RobertWell/pkgrove")
                    }
                    issueManagement {
                        system.set("Linear")
                        url.set("https://linear.app/hellostock")
                    }
                }
            }
        }
        repositories {
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/RobertWell/pkgrove")
                credentials {
                    username = System.getenv("GITHUB_ACTOR")
                    password = System.getenv("GITHUB_TOKEN")
                }
            }
            // HEL-123: LAN GitLab Maven registry (PAT-free registry consumption
            // for LAN CI consumers). Only configured inside GitLab CI — the env
            // supplies the in-cluster URL + ephemeral job token. http is the
            // accepted in-cluster hop (pod->service on a single node; the
            // job-scoped token expires with the job — same tradeoff as the
            // datakit deploy, documented there).
            val gitlabMavenUrl = System.getenv("PKGROVEKIT_GITLAB_MAVEN_URL")
            if (!gitlabMavenUrl.isNullOrBlank() && System.getenv("CI_JOB_TOKEN") != null) {
                maven {
                    name = "GitLabLan"
                    url = uri(gitlabMavenUrl)
                    isAllowInsecureProtocol = true
                    credentials(HttpHeaderCredentials::class) {
                        name = "Job-Token"
                        value = System.getenv("CI_JOB_TOKEN")
                    }
                    authentication { create<HttpHeaderAuthentication>("header") }
                }
            }
            // HEL-189: Maven Central (public, tokenless CONSUMPTION). GATED on
            // env like the others — only configured when the Central credentials
            // are present (in CI, for a tagged release). MAVEN_CENTRAL_URL points
            // at the OSSRH-compatible staging endpoint the owner's Central Portal
            // namespace exposes; final release is promoted via the Portal. See
            // docs/RELEASING.md. Requires PGP-signed artifacts (below).
            val centralUrl = System.getenv("MAVEN_CENTRAL_URL")
            val centralUser = System.getenv("MAVEN_CENTRAL_USERNAME")
            if (!centralUrl.isNullOrBlank() && !centralUser.isNullOrBlank()) {
                maven {
                    name = "MavenCentral"
                    url = uri(centralUrl)
                    credentials {
                        username = centralUser
                        password = System.getenv("MAVEN_CENTRAL_PASSWORD")
                    }
                }
            }
            // HEL-189: the Central PORTAL is not a Maven PUT endpoint — a release
            // is staged into a local maven-layout tree, zipped, and POSTed to
            // /api/v1/publisher/upload. Gated on CENTRAL_BUNDLE_DIR (release
            // tooling only; inert otherwise).
            val bundleDir = System.getenv("CENTRAL_BUNDLE_DIR")
            if (!bundleDir.isNullOrBlank()) {
                maven {
                    name = "CentralBundle"
                    url = uri("file://$bundleDir")
                }
            }
        }
    }

    // HEL-189: sign publications for Maven Central. GATED — only required/active
    // when SIGNING_KEY is provided (in-memory ASCII-armored PGP key + password
    // via env, no keyring file in the repo). Without it, unsigned publishes to
    // GitHub Packages / GitLab / mavenLocal keep working unchanged.
    extensions.configure<SigningExtension> {
        val signingKey = System.getenv("SIGNING_KEY")
        val signingPassword = System.getenv("SIGNING_PASSWORD")
        isRequired = !signingKey.isNullOrBlank()
        if (isRequired) {
            useInMemoryPgpKeys(signingKey, signingPassword)
            sign(extensions.getByType<PublishingExtension>().publications["maven"])
        }
    }
}
