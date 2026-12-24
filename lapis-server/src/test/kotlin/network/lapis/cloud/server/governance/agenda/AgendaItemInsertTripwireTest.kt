package network.lapis.cloud.server.governance.agenda

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * V1.9.386 -- every code path that inserts an `agenda_item` goes through [AgendaOrdering] (so "Sonstiges" stays last), or it is on this list with
 * a reason. A new inserting file fails here until it uses [AgendaOrdering] or is added with a reason.
 */
class AgendaItemInsertTripwireTest :
    FunSpec({
        // file name -> why it may insert without AgendaOrdering (empty = it must reference AgendaOrdering)
        val allowed =
            mapOf(
                "GovernanceService.kt" to "",
                "ProtocolApprovalItems.kt" to "",
                "MeetingTermElection.kt" to "",
                "MeetingTriggerOperations.kt" to "",
                "AgendaOrdering.kt" to "",
                "MeetingSeriesPlanner.kt" to
                    "writes the template into a FRESH Sitzung in template order; Sonstiges is the last template item",
                "StagingSeedGovernance.kt" to "staging seed data, explicit positions on fresh Sitzungen",
            )

        test("only the allowed files insert agenda items, and the ordinary ones use AgendaOrdering") {
            val root = File("src/main/kotlin")
            val inserting =
                root
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" && !it.path.contains("/generated/") }
                    .filter { it.readText().contains("AgendaItemTable.insert") }
                    .toList()
            val unexpected = inserting.map { it.name }.filterNot { it in allowed }
            withClue("agenda_item is inserted in files that are not on the tripwire list: $unexpected") { unexpected shouldBe emptyList() }
            inserting.filter { allowed.getValue(it.name).isEmpty() }.forEach { file ->
                withClue("${file.name} inserts agenda items and must use AgendaOrdering") {
                    file.readText().contains("AgendaOrdering") shouldBe true
                }
            }
        }
    })
