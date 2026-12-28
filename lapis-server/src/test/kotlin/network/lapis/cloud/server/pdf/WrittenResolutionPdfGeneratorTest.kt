package network.lapis.cloud.server.pdf

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.floats.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.WrittenResolutionMajority
import network.lapis.cloud.shared.domain.WrittenResolutionNotReachedReason
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import org.apache.pdfbox.pdmodel.common.PDRectangle

/** V1.9.405 -- [WrittenResolutionPdfGenerator]: every outcome, long input, nothing runs off the page. */
class WrittenResolutionPdfGeneratorTest :
    FunSpec({
        fun data(
            status: WrittenResolutionStatus,
            reason: WrittenResolutionNotReachedReason? = null,
            title: String = "Anschaffung eines Druckers",
            text: String = "Der Vorstand beschafft einen Drucker.",
        ) = WrittenResolutionPdfData(
            committeeName = "Vorstand",
            title = title,
            text = text,
            rule = WrittenResolutionRule.ALL_VOTE_MAJORITY,
            majority = WrittenResolutionMajority.TWO_THIRDS,
            startedAt = LocalDateTime(2030, 5, 1, 9, 0),
            closesAt = LocalDateTime(2030, 5, 8, 9, 0),
            electorateCount = 7,
            electorateFrozenAt = LocalDateTime(2030, 5, 1, 9, 0),
            decidedAt = LocalDateTime(2030, 5, 7, 12, 30),
            status = status,
            reason = reason,
            votesYes = 4,
            votesNo = 1,
            votesAbstain = 1,
            votesMissing = 1,
            resolutionNumber = if (status == WrittenResolutionStatus.NOT_REACHED) null else "B-2030-007",
        )

        fun render(d: WrittenResolutionPdfData) =
            WrittenResolutionPdfGenerator.generate(
                data = d,
                organizationName = "Testverein",
                organizationAddressLines = listOf("Weg 1"),
            )

        val longTitle = "Beschaffung ".repeat(25).take(300).trim()
        val longText = "Der Vorstand beschliesst die Anschaffung der Ausstattung. ".repeat(80).take(4000).trim()

        listOf(
            "adopted" to data(status = WrittenResolutionStatus.ADOPTED),
            "rejected" to data(status = WrittenResolutionStatus.REJECTED),
            "refused" to data(status = WrittenResolutionStatus.NOT_REACHED, reason = WrittenResolutionNotReachedReason.REFUSED),
            "deadline" to
                data(status = WrittenResolutionStatus.NOT_REACHED, reason = WrittenResolutionNotReachedReason.DEADLINE_MISSING_VOTES),
            "long" to data(status = WrittenResolutionStatus.ADOPTED, title = longTitle, text = longText),
        ).forEach { (name, d) ->
            test("$name: committee, deadline, result and all four counts are in the text, no page is empty, nothing leaves the page") {
                val bytes = render(d)
                val text = pdfText(bytes)
                text shouldContain "Umlaufbeschluss: Vorstand"
                text shouldContain d.title
                text shouldContain d.text
                text shouldContain "08.05.2030 09:00"
                text shouldContain "07.05.2030 12:30"
                text shouldContain ProtocolPdfTexts.text(key = ProtocolPdfTexts.WR_FIGURES, lang = "de", args = arrayOf("4", "1", "1", "1"))
                val result =
                    when (d.status) {
                        WrittenResolutionStatus.ADOPTED -> ProtocolPdfTexts.STATUS_ADOPTED
                        WrittenResolutionStatus.REJECTED -> ProtocolPdfTexts.STATUS_REJECTED
                        else -> ProtocolPdfTexts.WR_NOT_REACHED
                    }
                text shouldContain ProtocolPdfTexts.text(key = result)
                d.reason?.let {
                    val key =
                        if (it == WrittenResolutionNotReachedReason.REFUSED) {
                            ProtocolPdfTexts.WR_REASON_REFUSED
                        } else {
                            ProtocolPdfTexts.WR_REASON_DEADLINE
                        }
                    text shouldContain ProtocolPdfTexts.text(key = key)
                }
                pdfPageTexts(bytes) shouldNotContain ""
                pdfRightmostGlyphEdge(bytes) shouldBeLessThanOrEqual PDRectangle.A4.width - 56f
            }
        }

        test("a title of one very long word is broken instead of running off the page") {
            val bytes = render(data(status = WrittenResolutionStatus.ADOPTED, title = "W".repeat(300)))
            pdfRightmostGlyphEdge(bytes) shouldBeLessThanOrEqual PDRectangle.A4.width - 56f
            pdfText(bytes).replace(" ", "") shouldContain "W".repeat(300)
        }

        test("the fonts are WinAnsi only: Cyrillic user text is printed as question marks, German and umlauts stay (known limitation)") {
            val bytes = render(data(status = WrittenResolutionStatus.ADOPTED, title = "Бюджет Übersicht"))
            val text = pdfText(bytes)
            text shouldContain "?????? Übersicht"
            text.contains("Бюджет") shouldBe false
        }
    })
