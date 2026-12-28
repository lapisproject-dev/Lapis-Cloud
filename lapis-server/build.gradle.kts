import java.time.Duration

plugins {
    alias(libs.plugins.kotlin.jvm)
    // V0.4.2 Letterxpress postal-mail dispatch: first `@Serializable` classes declared directly in
    // this module (LetterxpressPostalMailProvider's request/response wire-shape data classes) --
    // without the compiler plugin, `@Serializable` compiles but generates no serializer at runtime,
    // failing with a SerializationException the first time one of these classes is (de)serialized.
    alias(libs.plugins.kotlin.serialization)
    application
}

kotlin {
    // Kept in lockstep with lapis-shared — see the comment there. Needed
    // to load Kilua RPC's JVM-25-compiled classes at runtime.
    jvmToolchain(25)
}

application {
    mainClass.set("network.lapis.cloud.server.ApplicationKt")
    // V1.9.38: pin the JVM default zone to UTC in the generated start script (DEFAULT_JVM_OPTS). Defence in depth next to
    // `ENV TZ=UTC` in the Dockerfile and `TZ: UTC` in the compose files: a `JAVA_TOOL_OPTIONS` set by an operator would
    // silently replace a Dockerfile `ENV JAVA_TOOL_OPTIONS`, but it cannot remove an argument baked into the script.
    // The server code does not depend on it (ServerClock.zone is a constant UTC) -- this only keeps third-party
    // libraries that read the default zone consistent with the storage zone.
    //
    // V1.9.390 (REL-05): `-XX:+ExitOnOutOfMemoryError` ends the JVM on a real OutOfMemoryError instead of leaving a half-dead process
    // behind, so the container restart policy takes over. `-XX:MaxRAMPercentage=25.0` makes the former implicit default explicit (no
    // behaviour change for instances without a memory limit; the host is shared with Postgres, LiveKit and egress). An operator who sets
    // a `mem_limit` raises it via LAPIS_JAVA_OPTS (the start script appends $JAVA_OPTS after these defaults, so a later -XX flag wins).
    // Heap dumps are deliberately NOT enabled: they contain personal data and secrets.
    applicationDefaultJvmArgs = listOf("-Duser.timezone=UTC", "-XX:+ExitOnOutOfMemoryError", "-XX:MaxRAMPercentage=25.0")
}

dependencies {
    // V1.9.333 security floor (test classpath only): guava arrives through the kUML layout engine (ELK, range [15.0,)).
    constraints {
        testImplementation(libs.guava.floor) {
            because("GHSA fix since 33.7.2; ELK declares the open range [15.0,) so the resolved version would depend on the cache")
        }
    }
    implementation(project(":lapis-shared"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.compression)
    implementation(libs.ktor.server.partial.content)
    implementation(libs.ktor.server.auto.head.response)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.forwarded.header)
    implementation(libs.logback.classic)
    // V0.5.5 DSGVO-Vollausbau: first kotlin-logging use in this module -- house rule (CLAUDE.md
    // "Kotlin-Code-Konvention") is kotlin-logging exclusively, never java.util.logging/direct
    // SLF4J/println. logback-classic above is its SLF4J runtime backend.
    implementation(libs.kotlin.logging.jvm)

    // V0.4.2 Letterxpress postal-mail dispatch — see gradle/libs.versions.toml for why these are
    // new (first outbound-HTTP-client need in this repo). ktor.serialization.kotlinx.json is
    // already declared above and is shared by the client- and server-side content-negotiation
    // plugins alike.
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    // V1.9.226 LupaBB sync: HTTP Digest (first-party Ktor module, same version line as the client above)
    implementation(libs.ktor.client.auth)

    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.exposed.dao)
    implementation(libs.exposed.java.time)
    implementation(libs.exposed.kotlin.datetime)
    implementation(libs.flyway.core)
    implementation(libs.flyway.database.postgresql)
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.pdfbox)

    // V1.4.3.2 Veranstaltungs-Ticketing — see gradle/libs.versions.toml for the library-choice
    // rationale (Apache-2.0, :core only, no javase/jai-imageio).
    implementation(libs.zxing.core)

    // V0.7.1 Authentifizierung — see PasswordHasher KDoc for why bcrypt over Argon2id.
    implementation(libs.bcrypt)

    // V1.4.34 Nachrichten-/Artikel-Modul — see gradle/libs.versions.toml for the library-choice
    // rationale (Apache-2.0, pure JVM, no transitive deps).
    implementation(libs.commonmark)

    // V0.8.2 OIDC-Gastzugang-Federation — see gradle/libs.versions.toml for why a library was
    // chosen over hand-rolling (departure from V0.8.1's HTTP-Signatures posture).
    implementation(libs.nimbus.jose.jwt)

    // V1.2.3 Echter SMTP-Versand -- see gradle/libs.versions.toml for the library-choice/license
    // rationale. runtimeOnly for angus-mail: it is discovered via the JavaMail
    // META-INF/services/jakarta.mail.Provider ServiceLoader mechanism at runtime, never referenced
    // by class name from our code -- the compile classpath only needs jakarta.mail-api. Do NOT
    // introduce a shadow/fat-jar for :lapis-server (installDist keeps jars separate) -- a naive
    // jar-merge clobbers that services file and breaks provider lookup at runtime.
    implementation(libs.jakarta.mail.api)
    runtimeOnly(libs.angus.mail)

    // Welle V1.9.7 "SuperMailer" Teil A -- see gradle/libs.versions.toml for the library-choice/
    // license rationale. `implementation`, NOT `runtimeOnly`: MailingHtmlSanitizer references
    // org.jsoup.* types directly.
    implementation(libs.jsoup)

    // V1.9.222 Bildergalerie -- WebP decoder (the JDK has none), see gradle/libs.versions.toml for the license/security rationale.
    // `runtimeOnly`:
    // it is discovered through ImageIO's ServiceLoader, no `com.twelvemonkeys` type is referenced from our code.
    runtimeOnly(libs.twelvemonkeys.imageio.webp)

    // V1.4.14 Wave 2 FinTS/HBCI-Live-Kontoabruf -- see gradle/libs.versions.toml for the
    // library-choice/license rationale. `implementation`, NOT `runtimeOnly`: unlike angus-mail we
    // reference `org.kapott.*` types directly (Hbci4jFinTsClient/Hbci4jRawMt940Extractor). ONLY
    // lapis-server -- never lapis-shared/lapis-client, see FinTsClient.kt KDoc "kein hbci4j-Typ
    // erscheint in einer oeffentlichen Signatur".
    implementation(libs.hbci4j.core)

    // V1.1.3 Soziales Netzwerk "Öffentlicher SEO-Lesepfad" — see gradle/libs.versions.toml for the
    // license-/dependency-choice rationale. NUR hier: lapis-shared/lapis-client bekommen dies NICHT
    // (der KVision-Client baut sein DOM über KVision-Komponenten, nicht über HTML-Strings; eine
    // gemeinsame Dependency würde nur die JS-Bundle-Größe erhöhen und einen zweiten, konkurrierenden
    // Renderweg im Client legitimieren). Bewusst NICHT io.ktor:ktor-server-html-builder — siehe
    // SocialPublicHtml.kt Datei-Header für die Begründung (Rendering nach String, nicht direkt in
    // den Response-Stream).
    implementation(libs.kotlinx.html.jvm)

    // V1.4.35 Wiederkehrende Veranstaltungen (RFC 5545 RRULE) -- see gradle/libs.versions.toml for
    // the library-choice rationale. Groovy and jparsec are excluded: both are only needed by
    // ical4j's ContentBuilder DSL / filter-expression features, neither of which this repo uses
    // (only net.fortuna.ical4j.model.Recur) -- Groovy 3 + JDK 25 would be an unnecessary,
    // ungoverned risk to carry onto the runtime classpath. Ical4jClasspathSmokeTest asserts these
    // stay absent.
    implementation(libs.ical4j) {
        exclude(group = "org.apache.groovy")
        exclude(group = "org.codehaus.groovy")
        exclude(group = "org.jparsec")
    }

    // Pre-existing gap found+fixed during V0.7.3 review round 1: h2 was testImplementation-only,
    // so `DatabaseConfig`'s own documented "LAPIS_DB_URL unset -> in-memory H2, zero external
    // setup" default was actually unusable via `./gradlew :lapis-server:run` (H2 driver missing
    // from the runtime classpath -- ClassNotFoundException: org.h2.Driver). runtimeOnly (not
    // implementation) keeps it out of the compile classpath, matching the "test/dev convenience
    // only" posture the KDoc already describes; production deployments still select the real
    // `postgresql` driver via `LAPIS_DB_URL`.
    runtimeOnly(libs.h2)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.server.auth)
    testImplementation(libs.kotest.runner.junit5)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotest.property)
    testImplementation(libs.h2)
    // Test-only fake HTTP responder for LetterxpressPostalMailProviderTest — see
    // gradle/libs.versions.toml.
    testImplementation(libs.ktor.client.mock)
    // Test-only self-signed-cert generator for FederationIpPinningTest's TLS hostname-verification
    // test (DNS-rebinding fix) — see gradle/libs.versions.toml.
    testImplementation(libs.ktor.network.tls.certificates)

    // kUML MDA persistence pipeline (ADR-0016) — see gradle/libs.versions.toml for why these
    // are test-scoped only. Drives SchemaDriftTest: evaluates src/main/kuml/*.kuml.kts via
    // KumlScriptHost, runs UmlToErmTransformer -> ErmToExposedTransformer / ErmSqlDdlGenerator,
    // and diffs the result against the real H2-migrated schema and the hand-written Table
    // objects (verification-only — the hand-written Table objects remain the compiled/runtime
    // artifact; see docs/architecture/domain-model.adoc "MDA-Pipeline / ADR-0016").
    testImplementation(libs.kuml.core.model)
    testImplementation(libs.kuml.core.dsl)
    testImplementation(libs.kuml.core.script)
    testImplementation(libs.kuml.metamodel.uml)
    testImplementation(libs.kuml.metamodel.erm)
    testImplementation(libs.kuml.profile.api)
    testImplementation(libs.kuml.profile.erm)
    testImplementation(libs.kuml.codegen.api)
    testImplementation(libs.kuml.codegen.m2m)
    testImplementation(libs.kuml.transform.uml.to.erm)
    testImplementation(libs.kuml.codegen.m2m.exposed)
    testImplementation(libs.kuml.gen.sql)
    testImplementation(libs.kotlin.scripting.jvm.host)
    testImplementation(libs.kotlin.scripting.common)
    testImplementation(libs.kotlin.scripting.jvm)
}

// V0.7.1 Authentifizierung -- operator-run, one-time admin bootstrap for a fresh REAL deployment
// (no member-onboarding workflow exists yet, see AdminBootstrap KDoc). Reads
// LAPIS_BOOTSTRAP_ADMIN_EMAIL/LAPIS_BOOTSTRAP_ADMIN_PASSWORD/LAPIS_DB_URL (etc.) from the
// environment, never from Gradle properties (keeps the password out of the Gradle invocation /
// shell history / `ps` output): `LAPIS_BOOTSTRAP_ADMIN_EMAIL=... LAPIS_BOOTSTRAP_ADMIN_PASSWORD=...
// ./gradlew :lapis-server:bootstrapAdmin`. Two modes -- see AdminBootstrap KDoc "Two modes".
tasks.register<JavaExec>("bootstrapAdmin") {
    group = "application"
    description =
        "One-time CLI: sets an existing member's admin password, or (with " +
        "LAPIS_BOOTSTRAP_ADMIN_DISPLAY_NAME also set) creates the very first member+admin " +
        "row on a genuinely fresh deployment (V0.7.1 Authentifizierung)."
    mainClass.set("network.lapis.cloud.server.bootstrap.AdminBootstrapKt")
    classpath = sourceSets["main"].runtimeClasspath
}

// Operator-run repair for the recurring "V1__baseline.sql in-place edit changed its checksum"
// situation every wave that widens an existing CHECK/adds a column via that file hits (see
// FlywayRepair KDoc for the full mechanism). Reads LAPIS_DB_URL/LAPIS_DB_USER/LAPIS_DB_PASSWORD
// from the environment, never from Gradle properties, same reasoning as bootstrapAdmin above.
tasks.register<JavaExec>("flywayRepair") {
    group = "application"
    description =
        "One-time CLI: runs Flyway repair() against LAPIS_DB_URL to realign flyway_schema_history " +
        "checksums with the current migration files on disk -- run BEFORE the next deploy whenever " +
        "a wave edits V1__baseline.sql in place (see CHANGELOG.md's recurring OPERATOR NOTE)."
    mainClass.set("network.lapis.cloud.server.bootstrap.FlywayRepairKt")
    classpath = sourceSets["main"].runtimeClasspath
}

// V1.2.11 "Einmaliger CSV-Mitglieder-Import" -- one-time, operator-run CLI for the PdV CRM CSV
// import (PdV instance only, see MemberCsvImport KDoc). Reads ALL inputs from the environment,
// never from Gradle properties -- same reasoning as bootstrapAdmin/flywayRepair above (keeps
// values out of shell history / `ps` output). Default is a Trockenlauf (dry run); only
// LAPIS_MEMBER_IMPORT_COMMIT=true actually writes.
tasks.register<JavaExec>("importMembersFromCsv") {
    group = "application"
    description =
        "One-time CLI: imports a CRM CSV export into the member table (PdV instance only -- see " +
        "MemberCsvImport KDoc). Dry-run unless LAPIS_MEMBER_IMPORT_COMMIT=true."
    mainClass.set("network.lapis.cloud.server.bootstrap.MemberCsvImportKt")
    classpath = sourceSets["main"].runtimeClasspath
}

// Settings shared by `test` and `postgresTest` -- kept in ONE place so the two lanes cannot drift.
fun Test.configureLapisTestJvm() {
    useJUnitPlatform()
    // Specs create temporary files and mostly leave them behind, which filled /tmp. Each test task gets its own java.io.tmpdir under
    // build/, emptied before the run and removed by the finalizer below (also after a failed run).
    val testTmp =
        project.layout.buildDirectory
            .dir("test-tmp/$name")
            .get()
            .asFile
    systemProperty("java.io.tmpdir", testTmp.absolutePath)
    doFirst {
        testTmp.deleteRecursively()
        testTmp.mkdirs()
    }
    finalizedBy("${name}TmpCleanup")
    // Gradle's default test-worker heap is 512 MB. The suite (11k+ tests, one in-memory H2 per fork) outgrew it: the
    // PartgXlsxReaderHostileTest zip-bomb spec died with an OutOfMemoryError in the full run (V1.9.239) while it passed alone.
    // V1.9.386: 1 GB ran out again at about 13k tests (StagingSeedPartsTest died with an OutOfMemoryError in the full run, passing alone), so 2 GB.
    maxHeapSize = "2g"
    // V0.7.1 Authentifizierung -- the ONLY place that sets this JVM system property. Read once by
    // network.lapis.cloud.server.security.AuthTestMode at class-init time to gate the legacy
    // X-Member-Id trusted-header fallback (see that object's KDoc "Two independent locks"). A real
    // server process started outside this Gradle `test` task JVM never has this property set.
    systemProperty("lapis.test.mode", "true")
    // DNS-rebinding fix (feature/dns-rebinding-fix): FederationIpPinningTest's "T1" group proves
    // the rebinding-attack precondition is real by having a custom java.net.spi.InetAddressResolverProvider
    // test double (RebindingSimulationInetAddressResolverProvider) return a different address on
    // successive lookups of a synthetic hostname. Without disabling the JVM's OWN positive
    // address-cache (sun.net.InetAddressCachePolicy, which sits in front of the resolver SPI and
    // would otherwise serve the first lookup's result on every subsequent call within this cache's
    // TTL, masking the very thing T1 needs to observe), the second lookup would come back from that
    // cache instead of hitting the test double's resolver a second time. "sun.net.inetaddr.ttl" is
    // the standard system-property fallback InetAddressCachePolicy reads when the primary
    // java.security property ("networkaddress.cache.ttl") is unset -- setting it here, as a JVM
    // argument, takes effect from JVM startup regardless of which test class in this module happens
    // to trigger the first DNS resolution. Test-JVM-only; a real server process never has this set.
    systemProperty("sun.net.inetaddr.ttl", "0")
    systemProperty("sun.net.inetaddr.negative.ttl", "0")
    // V1.9.38: `-PtestTimeZone=Europe/Berlin` runs the whole suite with a non-UTC process zone (JVM default zone AND the
    // `TZ` environment variable), proving that no server code path depends on the environment's zone.
    providers.gradleProperty("testTimeZone").orNull?.let { zoneId ->
        systemProperty("user.timezone", zoneId)
        environment("TZ", zoneId)
    }
}

listOf("test", "postgresTest", "postgresTestPart2").forEach { testTask ->
    tasks.register<Delete>("${testTask}TmpCleanup") { delete(layout.buildDirectory.dir("test-tmp/$testTask")) }
}

tasks.test {
    configureLapisTestJvm()
    // V1.9.58: spec classes are spread over several test JVMs. Each JVM owns its own in-memory H2 database
    // (DatabaseConfig names it per JVM), so forks never share database state. CI pins the value with
    // `-Plapis.test.forks=4`; locally it defaults to half the cores, capped at 4. Kotest's own in-JVM spec
    // parallelism stays OFF (the H2 database and the admin isolation of PeerFixture are JVM-global).
    maxParallelForks =
        providers
            .gradleProperty("lapis.test.forks")
            .map(String::toInt)
            .getOrElse((Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4))
    // V1.9.37: the Postgres lane (specs tagged "Postgres") runs in its own task below.
    systemProperty("kotest.tags", "!Postgres")
}

// V1.9.37 Postgres test lane -- see docs/architecture/postgres-test-lane.adoc. Needs a DISPOSABLE
// PostgreSQL instance (LAPIS_TEST_POSTGRES_URL/_USER/_PASSWORD from the environment); without the
// variable the task is SKIPPED. The credentials are deliberately NOT read here (never a task input,
// never visible to the configuration cache or a build scan): the forked test worker inherits the
// daemon's environment.
// The lane is split into TWO tasks (`postgresTest` = part 1, `postgresTestPart2` = part 2) because the whole lane needs about
// 23 minutes on a busy workstation and no longer fits one 20-minute timeout. The spec classes (declared names containing "Postgres") are sorted and dealt
// out alternately, so both parts stay about equally long and new specs are picked up automatically. Both run against the same
// disposable database, one after the other (part 2 runs after part 1). `-Plane.tests=<pattern>` narrows part 1 to one spec and
// switches part 2 off.
val postgresLaneSpecs: List<String> =
    run {
        val declaration = Regex("""^\s*(?:\w+\s+)*(?:class|object)\s+(\w*Postgres\w*)""", RegexOption.MULTILINE)
        fileTree("src/test/kotlin")
            .matching { include("**/*.kt") }
            .files
            .flatMap { file -> declaration.findAll(file.readText()).map { it.groupValues[1] }.toList() }
            .toSortedSet()
            .toList()
    }

fun registerPostgresLane(
    taskName: String,
    part: Int,
): TaskProvider<Test> =
    tasks.register<Test>(taskName) {
        group = "verification"
        description =
            "Postgres test lane, part $part of 2 (needs LAPIS_TEST_POSTGRES_URL; skipped otherwise). " +
            "See docs/architecture/postgres-test-lane.adoc"
        testClassesDirs = sourceSets["test"].output.classesDirs
        classpath = sourceSets["test"].runtimeClasspath
        configureLapisTestJvm()
        systemProperty("kotest.tags", "Postgres")
        // Kotest instantiates every spec it cannot exclude by annotation to inspect its tags, and some
        // legacy H2 specs touch the database in their constructor -- so the lane's class set is
        // narrowed by NAME as well. Convention: every lane spec has "Postgres" in its class name
        // (enforced by PostgresLaneNamingTest).
        val narrowed = providers.gradleProperty("lane.tests").orNull
        if (narrowed != null) {
            // An extra `--tests` would only ADD to this include; a narrowed run belongs to part 1 alone.
            if (part == 1) filter.includeTestsMatching(narrowed)
        } else {
            val mine = postgresLaneSpecs.filterIndexed { index, _ -> index % 2 == part - 1 }
            mine.forEach { filter.includeTestsMatching("*.$it") }
            // No spec in this part (only possible with no specs at all): do not fall back to "run everything".
            filter.isFailOnNoMatchingTests = false
        }
        if (part == 2) {
            // mustRunAfter, not shouldRunAfter: `org.gradle.parallel=true` would otherwise start both parts in the same second on the same
            // disposable database and halve the point of the split (the first CI run of v0.49.0 lost part 1 to its 20-minute timeout that way).
            mustRunAfter(tasks.named("postgresTest"))
        } else {
            shouldRunAfter(tasks.test)
        }
        // External database state is not a task input: never up-to-date, never served from the build
        // cache (the build cache is on, also in CI -- a cached result would prove nothing).
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
        // Only the PRESENCE of the variable is read (a configuration-cache input), never its value.
        val urlConfigured = providers.environmentVariable("LAPIS_TEST_POSTGRES_URL").isPresent
        onlyIf("LAPIS_TEST_POSTGRES_URL is set") { urlConfigured }
        if (part == 2) onlyIf("no -Plane.tests narrowing (a narrowed run is part 1 alone)") { narrowed == null }
        // 60 minutes per part: on the shared CI runner (4 vCPU) a passing part 1 took 34 to 44 minutes (2026-12-27), so 45 minutes aborted
        // runs without a failing test.
        timeout.set(Duration.ofMinutes(60))
    }

val postgresTest = registerPostgresLane("postgresTest", 1)
val postgresTestPart2 = registerPostgresLane("postgresTestPart2", 2)

tasks.named("check") { dependsOn(postgresTest, postgresTestPart2) }

// V1.9.216 "Themes per Datei": validates a LAPIS_THEME_PATH directory (theme.json + woff2 files) exactly as the server loads
// it, prints one JSON document and exits non-zero on errors. Usage: ./gradlew -q :lapis-server:validateTheme -Ptheme=<dir>
// (-q keeps Gradle's own output off stdout; a failing theme ends with Gradle's "BUILD FAILED", the JSON above it is the report).
// A relative -Ptheme resolves against the repository root. Inside the container there is no Gradle:
// java -cp '/app/server/lib/*' network.lapis.cloud.server.theme.ThemeValidatorCli /app/theme
tasks.register<JavaExec>("validateTheme") {
    group = "verification"
    description = "Validates a LAPIS_THEME_PATH directory (theme.json + fonts), prints JSON, exits non-zero on errors."
    mainClass.set("network.lapis.cloud.server.theme.ThemeValidatorCli")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootDir
    val themeArg = providers.gradleProperty("theme")
    argumentProviders.add(CommandLineArgumentProvider { listOfNotNull(themeArg.orNull) })
}
