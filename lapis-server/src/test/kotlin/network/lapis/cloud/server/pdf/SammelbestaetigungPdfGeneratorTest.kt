package network.lapis.cloud.server.pdf

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.OrganizationSettingsDto
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import java.math.BigDecimal

private fun text(bytes: ByteArray): Pair<Int, String> =
    Loader.loadPDF(bytes).use { document -> document.numberOfPages to PDFTextStripper().getText(document) }

private fun donor() =
    MemberDto(
        id = "1",
        displayName = "Anna Beispiel",
        email = "a@example.org",
        status = MemberStatus.ACTIVE,
        joinedAt = LocalDate(2020, 1, 1),
        role = AccountRole.MEMBER,
        street = "Teststrasse 1",
        postalCode = "38100",
        city = "Braunschweig",
        country = "Deutschland",
    )

private fun organization(party: Boolean) =
    OrganizationSettingsDto(
        id = "o",
        name = "Verein",
        street = "Weg 2",
        postalCode = "38100",
        city = "Braunschweig",
        country = "Deutschland",
        bankIban = null,
        bankBic = null,
        taxExemptionAuthority = "Musterstadt",
        taxExemptionDate = LocalDate(2024, 1, 1),
        postalMailEnabled = false,
        isPoliticalParty = party,
    )

/** V1.9.400 -- the required elements of the collective receipt. It proves presence, not that the wording is legally sound. */
class SammelbestaetigungPdfGeneratorTest :
    FunSpec({
        val lines =
            listOf(
                CollectiveReceiptLine(date = LocalDate(2025, 2, 1), amount = BigDecimal("100.00")),
                CollectiveReceiptLine(date = LocalDate(2025, 3, 1), amount = BigDecimal("20.50")),
            )

        test("heading, total in figures and words, period, lines and the confirmation sentences; association basis") {
            val (_, content) =
                text(
                    SammelbestaetigungPdfGenerator.generate(
                        calendarYear = 2025,
                        lines = lines,
                        donor = donor(),
                        organization = organization(party = false),
                    ),
                )
            content shouldContain "Sammelbestaetigung ueber Geldzuwendungen"
            content shouldContain "§ 10b"
            content shouldContain "einhundertzwanzig Euro"
            content shouldContain "01.01.2025"
            content shouldContain "31.12.2025"
            content shouldContain "01.02.2025"
            content shouldContain "01.03.2025"
            content shouldContain "kein"
        }

        test("a political party cites § 34g") {
            text(
                SammelbestaetigungPdfGenerator.generate(
                    calendarYear = 2025,
                    lines = lines,
                    donor = donor(),
                    organization = organization(party = true),
                ),
            ).second shouldContain
                "§ 34g"
        }

        test("a thousand donations fit on several pages") {
            val many =
                (1..1_000).map { CollectiveReceiptLine(date = LocalDate(2025, 1 + it % 12, 1), amount = BigDecimal("1500.00")) }
            val (pages, content) =
                text(
                    SammelbestaetigungPdfGenerator.generate(
                        calendarYear = 2025,
                        lines = many,
                        donor = donor(),
                        organization = organization(party = false),
                    ),
                )
            (pages > 10) shouldBe true
            content shouldContain "eine Million"
        }
    })
