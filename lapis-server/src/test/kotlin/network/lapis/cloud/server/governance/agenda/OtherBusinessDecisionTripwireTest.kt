package network.lapis.cloud.server.governance.agenda

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * V1.9.386 -- no motion and no resolution may hang on "Sonstiges": every main-source file that writes `MotionTable.agendaItemId` or
 * `ResolutionTable.agendaItemId` calls [AgendaOrdering.requireDecidable] or is on this list with a reason.
 */
class OtherBusinessDecisionTripwireTest :
    FunSpec({
        val allowed =
            mapOf(
                "ResolutionBook.kt" to "",
                "MeetingSessionMotionOperations.kt" to "",
                "GovernanceService.kt" to "",
                "StagingSeedGovernance.kt" to "staging seed data on regular items",
            )

        test("the writers of the agenda item of a motion or a resolution refuse Sonstiges") {
            val root = File("src/main/kotlin")
            val writers =
                root
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" && !it.path.contains("/generated/") }
                    .filter {
                        val text = it.readText()
                        text.contains("MotionTable.agendaItemId] =") ||
                            (text.contains("ResolutionTable.insert") && text.contains("[agendaItemId] ="))
                    }.toList()
            val unexpected = writers.map { it.name }.filterNot { it in allowed }
            withClue("motion/resolution agenda item written in files not on the tripwire list: $unexpected") {
                unexpected shouldBe
                    emptyList()
            }
            writers.filter { allowed.getValue(it.name).isEmpty() }.forEach { file ->
                withClue("${file.name} must call AgendaOrdering.requireDecidable") {
                    file.readText().contains("requireDecidable") shouldBe true
                }
            }
        }
    })
