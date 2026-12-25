// V1.9.333 security floors for the Gradle PLUGIN classpath (shared by all `apply false` plugins below). These artifacts
// run only inside the Gradle build, never in the server, but the build is part of the supply chain and the dependency
// graph reports them as alerts. They arrive through com.gradleup.shadow (via the Kilua RPC plugin) and the Spring Boot
// buildpack platform. `require`, not `strictly`: a plugin that ships a newer version still wins. Remove an entry as soon
// as the plugin delivers at least this version itself (check with `./gradlew buildEnvironment`).
buildscript {
    dependencies {
        constraints {
            classpath("org.apache.logging.log4j:log4j-core") {
                version { require("2.25.5") }
                because("log4j-core: fixed from 2.25.5")
            }
            classpath("org.apache.logging.log4j:log4j-api") {
                version { require("2.25.5") }
                because("keeps log4j-api in step with log4j-core")
            }
            classpath("org.codehaus.plexus:plexus-utils") {
                version { require("4.0.3") }
                because("plexus-utils: fixed from 4.0.3")
            }
            classpath("org.apache.commons:commons-lang3") {
                version { require("3.18.0") }
                because("commons-lang3: fixed from 3.18.0 (reached through commons-compress)")
            }
            classpath("org.apache.httpcomponents.client5:httpclient5") {
                version { require("5.6.4") }
                because("httpclient5: fixed from 5.6.4 (GHSA-72q8-9rgw-5g6j)")
            }
            classpath("org.apache.httpcomponents.core5:httpcore5") {
                version { require("5.4.3") }
                because("httpcore5: fixed from 5.4.3")
            }
            classpath("org.apache.httpcomponents.core5:httpcore5-h2") {
                version { require("5.4.3") }
                because("httpcore5-h2: fixed from 5.4.3")
            }
            classpath("tools.jackson.core:jackson-core") {
                version { require("3.1.7") }
                because("jackson-core 3.x: fixed from 3.1.7")
            }
            classpath("tools.jackson.core:jackson-databind") {
                version { require("3.1.7") }
                because("jackson-databind 3.x: fixed from 3.1.7")
            }
        }
    }
}

plugins {
    // `base` gives the root project its own lifecycle `check` task (it has no
    // Kotlin plugin of its own) so `verifyDetektCoverage` below can hang off
    // it. Gradle's by-name task matching still runs every subproject's own
    // `check` exactly as before — this only adds one more (root-level) check.
    // Ported from kuml-dev/kUML's root build.gradle.kts.
    base
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kvision) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.kilua.rpc) apply false
    alias(libs.plugins.detekt) apply false
}

allprojects {
    group = "network.lapis.cloud"
    version = "0.62.0"
}

// Kotlin modules that provably cannot be covered by the RequireNamedArguments
// gate. Every entry needs a written justification in the module's own build
// script. Adding to this set is a review-gated decision.
//  - lapis-client: Kotlin/JS-only multiplatform module (no jvm() target — see
//    its own build.gradle.kts, `kotlin { js { browser { ... } } }` with no
//    accompanying `jvm()` block). Mirrors kuml-dev/kUML's kuml-wasm-playground
//    exemption: the detekt Gradle plugin only registers a type-resolution
//    compilation task (one with a classpath, able to run a RequiresAnalysisApi
//    rule) for jvm/androidJvm compilations — verified empirically against this
//    repo 2026-08-15 (`./gradlew :lapis-client:tasks --group verification`
//    shows only detektCommonMainSourceSet/detektJsMainSourceSet/
//    detektWebMainSourceSet/... — no detektMain*/detektTest* task at all,
//    unlike :lapis-shared, whose jvm() target produces detektMainJvm and
//    detektTestJvm). Without this exemption the module would silently pass
//    `check` with zero findings inspected, exactly the false-green failure
//    mode `verifyDetektCoverage` exists to catch. If lapis-client ever grows
//    a jvm() target, remove this exemption.
val lapisDetektExemptModules = setOf(":lapis-client")

// Apply ktlint (+ the custom Detekt RequireNamedArguments gate) to every
// subproject that carries a Kotlin JVM or Kotlin Multiplatform plugin
// (mirrors the kuml-dev/kUML root build convention).
subprojects {
    // The ruleset module itself must not be analysed by the ruleset it builds
    // (bootstrap cycle: detekt would need :lapis-detekt-rules:jar to lint
    // :lapis-detekt-rules). ktlint still applies to it.
    val isDetektRulesModule = path == ":lapis-detekt-rules"

    fun applyLapisLinters() {
        apply(plugin = "org.jlleitschuh.gradle.ktlint")

        // Never lint generated sources (e.g. Kilua RPC's KSP-generated
        // jvm/js/commonMain bindings under build/generated/ksp/**) — they are
        // not hand-written, are regenerated on every build, and ktlint's
        // implicit-dependency validation otherwise races the KSP task that
        // produces them.
        // V1.9.333 security floor: the ktlint CLI behind the plugin (1.5.0) drags in logback 1.3.14; raised to 1.5.34 (Dependabot 65/70/71, build-time linter only, not shipped).
        // ktlint 1.8.0 would fix it at the source, but it reports ~740 files here (new `when` formatting rules) -- that
        // reformatting is its own change. Stay on the 1.3 line (the JDK 8/11 line ktlint targets); remove this once ktlint moves.
        configurations.matching { it.name == "ktlint" || it.name.startsWith("ktlint") }.configureEach {
            resolutionStrategy.eachDependency {
                if (requested.group == "ch.qos.logback" && requested.version != null && requested.version!!.startsWith("1.3.")) {
                    useVersion("1.5.34")
                    because("Dependabot 65/70/71: logback-core fixed in 1.5.34 (ktlint CLI 1.5.0 pulls 1.3.14)")
                }
            }
        }

        plugins.withId("org.jlleitschuh.gradle.ktlint") {
            extensions.configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
                filter {
                    exclude {
                        entry ->
                        entry.file.path.contains("${java.io.File.separator}generated${java.io.File.separator}")
                    }
                }
            }
        }

        if (isDetektRulesModule) return
        if (path in lapisDetektExemptModules) return

        apply(plugin = "dev.detekt")

        extensions.configure<dev.detekt.gradle.extensions.DetektExtension>("detekt") {
            config.setFrom(rootProject.file("config/detekt/detekt.yml"))
            buildUponDefaultConfig = false // built-in rulesets stay off — see detekt.yml header
            ignoreFailures = false
            autoCorrect =
                providers.gradleProperty("lapis.detekt.autoCorrect")
                    .getOrElse("false")
                    .toBoolean()
        }

        dependencies.add("detektPlugins", project(":lapis-detekt-rules"))

        // Never analyse generated sources (e.g. Kilua RPC's KSP-generated
        // jvm/js/commonMain bindings under build/generated/ksp/**, registered
        // as extra source dirs on the very sourceSets detekt scans) — they are
        // not hand-written, are regenerated on every build (so any autocorrect
        // edit would be silently discarded on the next KSP run), and are not
        // "our own code" in the sense CLAUDE.md's Named-Parameters rule targets
        // even though their fully-qualified names sit under network.lapis.cloud.
        // (KSP's generator emits the code inside the consuming module's own
        // package, e.g. GeneratedRpcServiceManager's `bind(...)` calls resolve
        // to network.lapis.cloud.shared.rpc.AccountingServiceManager.bind).
        // Discovered 2026-08-15: a first full autocorrect pass over lapis-shared
        // left 819 residual findings that never converged across repeated runs
        // — all traced to dev.kilua.rpc.GeneratedRpcServiceManager(Jvm).kt under
        // build/generated/ksp/.
        //
        // Two failed approaches before this one, both worth recording so nobody
        // re-tries them:
        //  1. `exclude("**/generated/**")` (the glob-string PatternFilterable
        //     overload, mirroring ktlint's exclusion) — globs match paths
        //     *relative to each registered source root*, and the KSP-generated
        //     source root IS ".../build/generated/ksp/metadata/commonMain/
        //     kotlin" itself, so the relative path below it (e.g. "network/
        //     lapis/cloud/shared/rpc/AccountingService.kt") never contains a
        //     "generated" segment at all — silently matched nothing, all 819
        //     findings remained.
        //  2. `setSource(source.filter { ... })` — the detekt Kotlin-
        //     Multiplatform integration wires each compilation's source
        //     *after* this configureEach block runs (it reacts to the `kotlin
        //     { jvm() }` target block later in this module's own
        //     build.gradle.kts, which executes after the root script's
        //     `subprojects {}` closure that applies this plugin), then calls
        //     `detektTask.source(source)` — SourceTask's *appending* overload —
        //     re-adding the full unfiltered compilation source set on top of
        //     whatever this block had just set. Net effect: no change.
        // The closure-based `exclude(Spec<FileTreeElement>)` overload below
        // works because PatternFilterable exclude *patterns* are stored
        // separately from the source FileCollection itself and are applied
        // whenever `.getFiles()` is resolved, regardless of how many times
        // `source`/`source(...)` gets reassigned afterwards — and because the
        // Spec receives the FileTreeElement's absolute `.file`, not a root-
        // relative path, sidestepping failure mode 1 as well. Verified
        // 2026-08-15: reduced lapis-shared's mainJvm findings from 819 to 0.
        tasks.withType(dev.detekt.gradle.Detekt::class.java).configureEach {
            exclude { element ->
                element.file.path.contains("${java.io.File.separator}generated${java.io.File.separator}")
            }
        }

        // ── neutralise the no-type-resolution tasks ───────────────────────────
        // `detekt`, `detektMainSourceSet`, `detektCommonMainSourceSet`,
        // `detektJsMain`, … all run WITHOUT a classpath. A RequiresAnalysisApi
        // rule is skipped there, so they always pass and would make `check`
        // look green for modules the gate never actually inspected.
        tasks.withType(dev.detekt.gradle.Detekt::class.java).configureEach {
            val hasTypeResolution = name.startsWith("detektMain") || name.startsWith("detektTest")
            if (!hasTypeResolution) {
                enabled = false
            }
        }

        // ── wire the surviving type-resolution tasks into `check` ────────────
        tasks.named("check").configure {
            dependsOn(
                tasks.withType(dev.detekt.gradle.Detekt::class.java).matching { it.enabled },
            )
        }
    }

    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") { applyLapisLinters() }
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") { applyLapisLinters() }
}

// Structural guard against a Kotlin module that quietly has no working lint
// gate. Fails the build at *configuration-check* time — not by producing zero
// findings — if any Kotlin subproject ends up without a type-resolution
// detekt task in its `check` graph and is not on the documented exemption
// list. Ported from kuml-dev/kUML's root build.gradle.kts.
tasks.register("verifyDetektCoverage") {
    group = "verification"
    description = "Fails if any Kotlin subproject lacks a type-resolution detekt task wired into check."

    val offenders =
        subprojects.filter { sp ->
            val isKotlin =
                sp.pluginManager.hasPlugin("org.jetbrains.kotlin.jvm") ||
                    sp.pluginManager.hasPlugin("org.jetbrains.kotlin.multiplatform")
            if (!isKotlin) return@filter false
            if (sp.path == ":lapis-detekt-rules") return@filter false
            if (sp.path in lapisDetektExemptModules) return@filter false
            sp.tasks.withType(dev.detekt.gradle.Detekt::class.java)
                .none { it.enabled && (it.name.startsWith("detektMain") || it.name.startsWith("detektTest")) }
        }.map { it.path }

    doLast {
        check(offenders.isEmpty()) {
            "No type-resolution detekt task for: ${offenders.joinToString()}. " +
                "Either give the module a jvm() target, or add it to lapisDetektExemptModules " +
                "in the root build.gradle.kts WITH a written justification in the module's own " +
                "build script (see lapis-client)."
        }
    }
}

tasks.named("check") { dependsOn("verifyDetektCoverage") }

// ── i18n-Katalog-Wächter (Welle V1.4.1a "Öffentliche Website-Integration") ──────────────────────
// Alle acht gettext-Kataloge unter lapis-client/.../modules/i18n müssen dieselbe msgid-MENGE
// tragen (Ist-Zustand verifiziert: 1906 msgid je Katalog, keine Abweichung). Bis zu dieser Welle
// war das eine ungeprüfte Invariante -- der Fehler "neuer tr()-String nur in messages.pot und
// messages-en.po nachgetragen" ist wiederholt aufgetreten. Analog zu verifyDetektCoverage oben:
// hängt am Root-`check`, macht die Fehlerklasse strukturell unmöglich statt disziplinabhängig.
val i18nCatalogDirFile = file("lapis-client/src/jsMain/resources/modules/i18n")
val i18nCatalogNames =
    listOf(
        "messages.pot",
        "messages-en.po", "messages-es.po", "messages-fr.po", "messages-it.po",
        "messages-nl.po", "messages-pl.po", "messages-ru.po",
    )

/**
 * Config-Cache-safe worker for [tasks.register] `verifyI18nCatalogParity`'s `doLast` -- a real
 * `Action<Task>` object (not a script-level `fun`/lambda) so nothing here ever needs to serialize
 * a reference to the enclosing build script instance (Stolperfalle: a top-level script `fun`
 * called from inside a `doLast { }` lambda captures `this@Build_gradle` implicitly, which the
 * Configuration Cache cannot serialize -- see CLAUDE.md "kUML-Repo-Konventionen" §
 * "Configuration Cache"). Only plain `File`/`List<String>` constructor arguments are held as
 * fields; the msgid parser itself is a local function nested inside [execute], never a
 * script-level declaration.
 */
private class VerifyI18nCatalogParity(
    private val dirFile: File,
    private val names: List<String>,
) : Action<Task> {
    override fun execute(task: Task) {
        val catalogFiles = names.map { File(dirFile, it) }
        val missingFiles = catalogFiles.filter { !it.exists() }
        check(missingFiles.isEmpty()) {
            "verifyI18nCatalogParity: missing catalog file(s): ${missingFiles.joinToString { it.name }} " +
                "under ${dirFile.path} -- expected exactly: ${names.joinToString()}."
        }

        val actualPoFiles =
            dirFile
                .listFiles { f -> f.isFile && (f.name.endsWith(".po") || f.name.endsWith(".pot")) }
                ?.map { it.name }
                ?.toSet()
                .orEmpty()
        val unexpected = actualPoFiles - names.toSet()
        check(unexpected.isEmpty()) {
            "verifyI18nCatalogParity: new catalog(s) found but not registered: ${unexpected.joinToString()} -- " +
                "add them to i18nCatalogNames in the root build.gradle.kts (verifyI18nCatalogParity)."
        }

        /**
         * Parses the msgid entries of a single gettext catalog file. Zeilenweise:
         * - a line starting with `msgid ` opens a new entry; the REST of that line is its first
         *   quoted segment, and every immediately following line that itself starts with `"` is a
         *   continuation segment appended to it (191 entries in this repo's catalogs use
         *   multi-line msgids -- a naive `grep '^msgid '` undercounts for exactly this reason).
         * - segments are stripped of their surrounding `"` and concatenated WITHOUT unescaping --
         *   the escape conventions are identical across every catalog, so comparing the raw
         *   quoted form is both correct and simpler than decoding `\n`/`\"`/etc.
         * - `#~ msgid` (127 obsolete entries in messages-en.po) does not start a line with
         *   `msgid ` and is therefore correctly ignored.
         * - the header entry `msgid ""` is counted like any other (present, identically, in all
         *   eight).
         * - `msgstr` lines never get collected as msgid continuations: the loop below closes the
         *   current entry the moment it sees any line that is neither `msgid ` nor a
         *   `"`-continuation.
         * - `msgid_plural`/`msgctxt` do not occur in this repo (verified: zero occurrences) and
         *   are deliberately NOT handled -- an occurrence fails this parser loudly (wrong entry
         *   count) rather than silently mis-parsing.
         */
        fun parseMsgIds(file: File): List<String> {
            val ids = mutableListOf<String>()
            var current: MutableList<String>? = null
            fun flush() {
                current?.let { segments -> ids += segments.joinToString(separator = "") { it.removeSurrounding("\"") } }
                current = null
            }
            file.forEachLine { rawLine ->
                val line = rawLine.trimEnd('\r')
                when {
                    line.startsWith("msgid ") -> {
                        flush()
                        current = mutableListOf(line.removePrefix("msgid ").trim())
                    }
                    current != null && line.trim().startsWith("\"") -> {
                        current!!.add(line.trim())
                    }
                    else -> flush()
                }
            }
            flush()
            return ids
        }

        val referenceFile = File(dirFile, "messages.pot")
        val referenceIds = parseMsgIds(referenceFile)
        val referenceDuplicates = referenceIds.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        check(referenceDuplicates.isEmpty()) {
            "verifyI18nCatalogParity: messages.pot itself contains duplicate msgid(s): " +
                referenceDuplicates.take(10).joinToString { "\"" + it.take(120) + "\"" }
        }
        val referenceSet = referenceIds.toSet()

        val failures = mutableListOf<String>()
        for (name in names) {
            if (name == "messages.pot") continue
            val file = File(dirFile, name)
            val ids = parseMsgIds(file)
            val duplicates = ids.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
            if (duplicates.isNotEmpty()) {
                failures +=
                    "$name contains duplicate msgid(s): " +
                        duplicates.take(10).joinToString { "\"" + it.take(120) + "\"" }
            }
            val idSet = ids.toSet()
            val missing = (referenceSet - idSet).take(10)
            val extra = (idSet - referenceSet).take(10)
            if (missing.isNotEmpty() || extra.isNotEmpty()) {
                failures +=
                    "$name has ${ids.size} msgid(s), messages.pot (reference) has ${referenceIds.size}. " +
                        (if (missing.isNotEmpty()) "Missing (up to 10): ${missing.joinToString { "\"" + it.take(120) + "\"" }}. " else "") +
                        (if (extra.isNotEmpty()) "Extra (up to 10): ${extra.joinToString { "\"" + it.take(120) + "\"" }}." else "")
            }
        }
        check(failures.isEmpty()) {
            "verifyI18nCatalogParity: msgid set mismatch across catalogs (see CLAUDE.md \"Welle V1.4.1a\"):\n" +
                failures.joinToString("\n")
        }
    }
}

tasks.register("verifyI18nCatalogParity") {
    group = "verification"
    description = "Fails if the eight gettext catalogs do not carry an identical msgid set."
    val catalogFiles: List<File> = i18nCatalogNames.map { File(i18nCatalogDirFile, it) }
    inputs.files(catalogFiles).withPropertyName("i18nCatalogs")
    doLast(VerifyI18nCatalogParity(dirFile = i18nCatalogDirFile, names = i18nCatalogNames))
}

tasks.named("check") { dependsOn("verifyI18nCatalogParity") }

// ── addCssClass-Wächter (Welle „Dunning-Warnband-Rollen + addCssClass-Sweep") ────────────────────
// Fünfter Vorfall derselben Laufzeit-Fehlerklasse (V0.7.3, Serienbrief-Welle, Videokonferenz-Welle
// V1.4.5.1.1, PaymentTransactionsScreen, TravelExpenseScreen): `addCssClass("a b")` (Singular)
// wirft `InvalidCharacterError` aus KVisions Patch-Zyklus, siehe CssClasses.kt. Muss im ROOT-Build
// hängen, nicht in lapis-detekt-rules: :lapis-client steht in lapisDetektExemptModules (Zeile 40)
// und würde von einer Detekt-Regel nie gesehen -- genau das Modul, in dem die Klasse auftritt.
val addCssClassJsMainRoot = file("lapis-client/src/jsMain/kotlin")
val addCssClassJsTestRoot = file("lapis-client/src/jsTest/kotlin")
val addCssClassScanRoots = listOf(addCssClassJsMainRoot, addCssClassJsTestRoot)

/**
 * Config-Cache-safe worker for [tasks.register] `verifyNoMultiClassAddCssClass`'s `doLast` -- same
 * `Action<Task>` idiom as [VerifyI18nCatalogParity] above, for the same reason (no script-object
 * capture). Only `List<File>` is held as a field; the scan logic is entirely local to [execute].
 *
 * Detection: `addCssClass("..."` where the quoted string contains a space or tab is flagged. The
 * regex anchors on the literal `addCssClass(` -- NOT `addCssClasses(` (the plural helper has an
 * extra `es` before the opening paren, so it never matches). Per-line comment stripping first: a
 * line becomes blank when its trimmed start is a `*` (KDoc line) or the two-char sequence
 * "slash-star" (a block-comment opener), and otherwise has its trailing `//` line-comment cut off;
 * stripping on `//` can in principle truncate a string literal that itself contains `//`, but that
 * can only ever shorten the scanned text, never fabricate a new
 * `addCssClass("... ..."` match -- so the check can under-report, never false-positive, from that
 * edge case. The per-file lines are then rejoined with `\n` *before* matching (not scanned one
 * line at a time) so a call whose argument list is wrapped across lines --
 * `addCssClass(\n    "alert alert-warning",\n)`, the common trailing-comma style in this codebase
 * (see e.g. `DunningCasesScreen.kt`/`DunningSettingsScreen.kt`) -- is still caught: `\s*` between
 * `addCssClass(` and the opening quote matches the intervening newline/indentation. The offending
 * line number is derived from the match's offset into the rejoined text. Accepted blind spot:
 * `addCssClass(someVariable)` is not text-detectable; the call sites of that shape in this
 * codebase (ApiKeysScreen, SepaBatchesScreen, MemberAnniversariesScreen, ConferenceScreen) were
 * manually verified to each pass a single class.
 */
private class VerifyNoMultiClassAddCssClass(
    private val sourceRoots: List<File>,
) : Action<Task> {
    override fun execute(task: Task) {
        val pattern = Regex("addCssClass\\(\\s*\"[^\"]*[ \\t][^\"]*\"")
        val offenders = mutableListOf<String>()
        for (rootDir in sourceRoots) {
            if (!rootDir.isDirectory) continue
            rootDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
                val codeLines =
                    f.readLines().map { raw ->
                        val trimmed = raw.trimStart()
                        if (trimmed.startsWith("*") || trimmed.startsWith("/*")) "" else raw.substringBefore("//")
                    }
                val joined = codeLines.joinToString("\n")
                pattern.findAll(joined).forEach { m ->
                    val line = joined.substring(0, m.range.first).count { it == '\n' } + 1
                    offenders += "${f.path}:$line"
                }
            }
        }
        check(offenders.isEmpty()) {
            "verifyNoMultiClassAddCssClass: singular addCssClass(...) with a space-separated " +
                "multi-class string found -- use addCssClasses(...) (lapis-client/.../CssClasses.kt) " +
                "instead; KVision's addCssClass adds ONE literal token and the DOM throws " +
                "InvalidCharacterError at runtime:\n" + offenders.joinToString("\n")
        }
    }
}

tasks.register("verifyNoMultiClassAddCssClass") {
    group = "verification"
    description = "Fails if a singular addCssClass(...) call passes a multi-class string."
    inputs.dir(addCssClassJsMainRoot).withPropertyName("addCssClassJsMainSources")
    inputs.dir(addCssClassJsTestRoot).withPropertyName("addCssClassJsTestSources")
    doLast(VerifyNoMultiClassAddCssClass(sourceRoots = addCssClassScanRoots))
}

tasks.named("check") { dependsOn("verifyNoMultiClassAddCssClass") }

// Dependabot (2026-11-10): the patched versions of most transitive npm packages (fast-uri, brace-expansion,
// follow-redirects, ...) come in by deleting their entries from `lapis-client/.kotlin-js-store/yarn.lock`
// and letting Yarn re-resolve within the existing semver ranges (the Kotlin `kotlinUpgradeYarnLock` task
// does not do that on its own). These two need a forced major bump because the range the Kotlin/JS
// toolchain (mocha) asks for only contains vulnerable versions. Yarn 1 resolutions take plain package names.
// Still open (2026-12-25): glob 10.5.0 and minimatch 9.0.9 below mocha 11.7.6 and karma-webpack 5.0.1 (GHSA-3g3m-2fjr-6pw4,
// GHSA-c859-jr93-m5j4, GHSA-g3hv-75wg-m249, all moderate, test tooling only). The fixes exist only in glob 13/14 and minimatch 11;
// a plain-name resolution would also hit glob 7 and minimatch 3 (karma-webpack, gettext-extractor, rimraf), and path resolutions
// ("mocha/glob") were tried and are ignored in this workspace layout. Goes away with a Kotlin toolchain that ships a newer mocha.
@Suppress("DEPRECATION")
rootProject.plugins.withType<org.jetbrains.kotlin.gradle.targets.js.yarn.YarnPlugin> {
    rootProject.extensions.getByType<org.jetbrains.kotlin.gradle.targets.js.yarn.YarnRootExtension>().apply {
        resolution("serialize-javascript", "7.1.4")
        resolution("diff", "8.0.4")
    }
}
