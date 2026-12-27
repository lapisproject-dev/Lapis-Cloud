package network.lapis.cloud.server.pdf

import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.domain.MemberDto
import network.lapis.cloud.shared.domain.OrganizationSettingsDto
import java.math.BigDecimal

/** One donation line of a collective receipt. */
data class CollectiveReceiptLine(
    val date: LocalDate,
    val amount: BigDecimal,
)

/**
 * V1.9.400 -- the "Sammelbestaetigung ueber Geldzuwendungen" of one donor and one calendar year: the same head, legal basis and confirmation
 * sentences as the individual receipt ([SpendenbescheinigungPdfGenerator]), the total in figures and words and every donation as one line.
 *
 * **The wording is NOT checked by a tax advisor** (like the individual receipt), which is why the feature is off by default.
 */
object SammelbestaetigungPdfGenerator {
    fun generate(
        calendarYear: Int,
        lines: List<CollectiveReceiptLine>,
        donor: MemberDto,
        organization: OrganizationSettingsDto,
    ): ByteArray {
        require(lines.isNotEmpty()) { "A collective receipt needs at least one donation" }
        val builder = LetterPdfBuilder()
        builder.letterhead(orgName = organization.name, orgAddressLines = organization.addressLines())
        builder.recipientAddress(donor.addressLines())
        val today = pdfIssueDate()
        builder.dateLine(place = organization.city ?: organization.name, date = today)
        builder.heading("Sammelbestaetigung ueber Geldzuwendungen")
        builder.paragraph(SpendenbescheinigungPdfGenerator.legalBasisParagraph(organization.isPoliticalParty))
        builder.paragraph("Name und Anschrift des Zuwendenden:\n" + donor.addressLines().joinToString("\n"))
        val total = lines.fold(BigDecimal.ZERO) { acc, line -> acc + line.amount }
        builder.paragraph(
            "Gesamtbetrag der Zuwendungen: ${formatEuro(total)} (in Worten: ${GermanAmountInWords.format(total)}).\n" +
                "Zeitraum: ${formatGermanDate(LocalDate(calendarYear, 1, 1))} bis ${formatGermanDate(LocalDate(calendarYear, 12, 31))}.",
        )
        builder.subHeading("Einzelaufstellung")
        lines
            .sortedBy { it.date }
            .forEach { line ->
                builder.monospaceLine(
                    "${formatGermanDate(line.date)}  Geldzuwendung  ${formatEuro(line.amount).padStart(AMOUNT_WIDTH)}",
                )
            }
        builder.gap()
        builder.paragraph(
            "Es handelt sich um Geldzuwendungen, die ausschliesslich zur Foerderung " +
                "steuerbeguenstigter Zwecke verwendet werden. Wir sind wegen Foerderung " +
                "steuerbeguenstigter Zwecke von der Koerperschaftsteuer befreit " +
                "(Freistellungsbescheid des Finanzamts ${organization.taxExemptionAuthority} " +
                "vom ${organization.taxExemptionDate?.let { formatGermanDate(it) }}).",
        )
        builder.paragraph(
            "Es wird bestaetigt, dass fuer die o.g. Zuwendungen keine Gegenleistung erbracht wurde " +
                "und dass es sich nicht um einen Mitgliedsbeitrag handelt.",
        )
        builder.dateLine(place = organization.city ?: organization.name, date = today)
        builder.signatureLine("Unterschrift")
        return builder.toByteArray()
    }

    private const val AMOUNT_WIDTH = 16
}
