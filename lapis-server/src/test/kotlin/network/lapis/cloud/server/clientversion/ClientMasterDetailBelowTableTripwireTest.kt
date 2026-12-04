package network.lapis.cloud.server.clientversion

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * V1.9.355: a converted record list never grows a detail section below its table again (the details have a page of their own), and the
 * PartG donor editor opens above its table. A static text scan; the behaviour is covered by the `*MasterDetailDomTest` Karma tests.
 */
private val SOURCES =
    File("../lapis-client/src/jsMain/kotlin/network/lapis/cloud/client")
        .let { if (it.exists()) it else File("lapis-client/src/jsMain/kotlin/network/lapis/cloud/client") }

private val CONVERTED =
    listOf(
        "SepaBatchesScreen.kt",
        "DunningCasesScreen.kt",
        "OpenItemsScreen.kt",
        "DonorsScreen.kt",
        "LedgerScreen.kt",
        "AuditLogScreen.kt",
        "DocumentsScreen.kt",
        "BankStatementImportScreen.kt",
        "CommunicationScreen.kt",
        "MailingListsScreen.kt",
    )

private val DETAIL_HEADING = Regex("""h2\(tr\("(Details|Kontodetails|Journaldetails|Spenderdetails|Versionen)"\)\)""")

private val PICK_ABOVE = Regex("""oben auswählen, um""")

private fun code(name: String): List<String> =
    SOURCES.resolve(name).readLines().filterNot { line ->
        line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }
    }

class ClientMasterDetailBelowTableTripwireTest :
    FunSpec({
        test("no converted record list has a detail section or a 'pick one above' hint") {
            CONVERTED
                .flatMap { name ->
                    code(name)
                        .filter { DETAIL_HEADING.containsMatchIn(it) || PICK_ABOVE.containsMatchIn(it) }
                        .map { "$name: ${it.trim()}" }
                }.shouldBeEmpty()
        }

        test("the PartG donor editor host is never moved below the donor table") {
            val text = code("PartyReportAnnexTab.kt").joinToString("\n")
            text.contains("val formHost = simplePanel()") shouldBe true
            text.contains("add(formHost)") shouldBe false
            (text.indexOf("val formHost = simplePanel()") < text.indexOf("val donorHost = simplePanel()")) shouldBe true
        }

        test("the detectors recognise a positive and a negative example") {
            DETAIL_HEADING.containsMatchIn("""    root.h2(tr("Details")) { addCssClass("h5") }""") shouldBe true
            DETAIL_HEADING.containsMatchIn("""    root.h2(tr("Konten")) { addCssClass("h5") }""") shouldBe false
            PICK_ABOVE.containsMatchIn("tr(\"Lauf oben auswählen, um Details zu sehen.\")") shouldBe true
        }
    })
