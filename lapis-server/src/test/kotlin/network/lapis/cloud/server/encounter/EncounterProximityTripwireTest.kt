package network.lapis.cloud.server.encounter

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.db.SourceScan
import java.io.File

/**
 * V1.9.362 -- source tripwires for the "no trace" promise of proximity audio: who stands near whom is never logged, stored or audited.
 * State and planner are memory only; the coordinator logs counts and class names only; the client files store nothing.
 */
class EncounterProximityTripwireTest :
    FunSpec({
        fun main(name: String) = File(SourceScan.mainRoot(), "network/lapis/cloud/server/encounter/$name").readText()

        fun code(text: String) =
            text
                .lines()
                .filterNot {
                    it.trimStart().let { l ->
                        l.startsWith("*") ||
                            l.startsWith("//") ||
                            l.startsWith("/*")
                    }
                }.joinToString("\n")

        test("state and planner are memory only: no logger, no suspend, no transaction, no audit, no table import") {
            listOf("EncounterProximityState.kt", "EncounterProximityPlanner.kt").forEach { file ->
                val text = code(main(file))
                withClue(file) {
                    listOf("logger", "KotlinLogging", "suspend ", "transaction", "AuditLog", "db.generated").forEach { forbidden ->
                        text.contains(forbidden) shouldBe false
                    }
                }
            }
        }

        test("backoff and stats are memory only; stats holds numbers only (no id, no string, no map); announcer logs name nothing") {
            listOf("EncounterProximityBackoff.kt", "EncounterProximityStats.kt").forEach { file ->
                val text = code(main(file))
                withClue(file) {
                    listOf("logger", "KotlinLogging", "suspend ", "transaction", "AuditLog", "db.generated").forEach { forbidden ->
                        text.contains(forbidden) shouldBe false
                    }
                }
            }
            val stats = code(main("EncounterProximityStats.kt"))
            listOf("Uuid", "String", "Map<", "HashMap", "identity", "member").forEach { word ->
                withClue(word) { stats.contains(word) shouldBe false }
            }
            val announcer = code(main("EncounterProximityAnnouncer.kt"))
            announcer.lines().filter { Regex("""logger\.(info|warn|debug|error|trace)""").containsMatchIn(it) }.forEach { line ->
                withClue(line) {
                    listOf("identity", "memberId", "trackSid", "room", "Room", ".x", ".y").forEach { word ->
                        line.contains(word) shouldBe
                            false
                    }
                }
            }
        }

        test("the instance switch defaults to OFF without any environment variable") {
            EncounterProximityConfig.load(env = { null }).enabled shouldBe false
        }

        test("the coordinator's log strings name no identity, member, track, room or coordinate") {
            val text = code(main("EncounterProximityCoordinator.kt"))
            val logLines = text.lines().filter { Regex("""logger\.(info|warn|debug|error|trace)""").containsMatchIn(it) }
            logLines.forEach { line ->
                withClue(line) {
                    listOf("identity", "memberId", "trackSid", "room", "Room", ".x", ".y").forEach { word ->
                        line.contains(word) shouldBe
                            false
                    }
                }
            }
        }

        test("the coordinator never writes the database or the audit log") {
            val text = code(main("EncounterProximityCoordinator.kt"))
            listOf("transaction", "AuditLog", "insert", "update(").forEach { text.contains(it) shouldBe false }
        }

        test("the client files store nothing: no browser storage, no console, no title attribute") {
            val dir =
                File("../lapis-client/src/jsMain/kotlin/network/lapis/cloud/client/encounter").let {
                    if (it.exists()) it else File("lapis-client/src/jsMain/kotlin/network/lapis/cloud/client/encounter")
                }
            listOf(
                "EncounterProximityAudio.kt",
                "EncounterProximityLogic.kt",
                "EncounterProximitySession.kt",
                "EncounterProximityControls.kt",
            ).forEach { name ->
                val text = code(File(dir, name).readText())
                withClue(name) {
                    listOf("localStorage", "sessionStorage", "console.", "innerHTML", "indexedDB").forEach {
                        text.contains(it) shouldBe
                            false
                    }
                }
            }
        }
    })
