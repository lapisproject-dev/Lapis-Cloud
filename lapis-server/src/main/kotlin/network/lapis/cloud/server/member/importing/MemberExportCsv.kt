package network.lapis.cloud.server.member.importing

import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.csv.SpreadsheetCsv
import network.lapis.cloud.server.rpc.MemberExportRow
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberExportColumn
import network.lapis.cloud.shared.domain.MemberStatus
import java.io.ByteArrayOutputStream

/**
 * The member export file: UTF-8 with BOM, `;`, CRLF, every header and cell through [SpreadsheetCsv] (formula guard). Dates are
 * `dd.MM.yyyy` and statuses German words, so the file can be read back by the importer.
 */
internal object MemberExportCsv {
    val DEFAULT_HEADERS: Map<MemberExportColumn, String> =
        mapOf(
            MemberExportColumn.DISPLAY_NAME to "Name",
            MemberExportColumn.EMAIL to "E-Mail",
            MemberExportColumn.STATUS to "Status",
            MemberExportColumn.JOINED_AT to "Eintrittsdatum",
            MemberExportColumn.REGIONAL_CHAPTER to "Landesverband",
            MemberExportColumn.TITLE to "Titel",
            MemberExportColumn.MEMBERSHIP_TIER to "Mitgliedschaftsstufe",
            MemberExportColumn.EXTERNAL_REFERENCE to "Externe Referenz",
            MemberExportColumn.COUNTRY to "Land",
            MemberExportColumn.FOUNDING_MEMBER to "Gründungsmitglied",
            MemberExportColumn.DATE_OF_DEATH to "Sterbedatum",
            MemberExportColumn.ROLE to "Rolle",
            MemberExportColumn.STREET to "Straße",
            MemberExportColumn.POSTAL_CODE to "Postleitzahl",
            MemberExportColumn.CITY to "Ort",
        )

    private fun status(status: MemberStatus): String =
        when (status) {
            MemberStatus.APPLICATION -> "Antrag"
            MemberStatus.ACTIVE -> "Aktiv"
            MemberStatus.GUEST -> "Gast"
            MemberStatus.WITHDRAWN -> "Ausgetreten"
            MemberStatus.REJECTED -> "Abgelehnt"
            MemberStatus.FRIEND -> "Freund"
            MemberStatus.DONOR -> "Spender"
            MemberStatus.DECEASED -> "Verstorben"
        }

    private fun role(role: AccountRole?): String =
        when (role) {
            null -> ""
            AccountRole.MEMBER -> "Mitglied"
            AccountRole.BOARD -> "Vorstand"
            AccountRole.TREASURER -> "Schatzmeister"
            AccountRole.ADMIN -> "Administrator"
        }

    private fun date(date: LocalDate?): String = date?.let { "%02d.%02d.%04d".format(it.day, it.month.ordinal + 1, it.year) }.orEmpty()

    fun cell(
        row: MemberExportRow,
        column: MemberExportColumn,
    ): String {
        val member = row.member
        return when (column) {
            MemberExportColumn.DISPLAY_NAME -> member.displayName
            MemberExportColumn.EMAIL -> member.email
            MemberExportColumn.STATUS -> status(member.status)
            MemberExportColumn.JOINED_AT -> date(member.joinedAt)
            MemberExportColumn.REGIONAL_CHAPTER -> member.regionalChapterName.orEmpty()
            MemberExportColumn.TITLE -> member.title.orEmpty()
            MemberExportColumn.MEMBERSHIP_TIER -> member.membershipTierName.orEmpty()
            MemberExportColumn.EXTERNAL_REFERENCE -> member.externalReference.orEmpty()
            MemberExportColumn.COUNTRY -> member.countryCode.orEmpty()
            MemberExportColumn.FOUNDING_MEMBER -> if (member.foundingMember) "ja" else "nein"
            MemberExportColumn.DATE_OF_DEATH -> date(member.dateOfDeath)
            MemberExportColumn.ROLE -> role(member.role)
            MemberExportColumn.STREET -> row.street.orEmpty()
            MemberExportColumn.POSTAL_CODE -> row.postalCode.orEmpty()
            MemberExportColumn.CITY -> row.city.orEmpty()
        }
    }

    fun render(
        rows: List<MemberExportRow>,
        columns: List<MemberExportColumn>,
        headerLabels: Map<MemberExportColumn, String>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(SpreadsheetCsv.UTF8_BOM)

        fun line(values: List<String>) {
            out.write((values.joinToString(";") { SpreadsheetCsv.field(value = it) } + "\r\n").toByteArray(Charsets.UTF_8))
        }
        line(columns.map { headerLabels[it]?.takeIf { label -> label.isNotBlank() } ?: DEFAULT_HEADERS.getValue(it) })
        rows.forEach { row -> line(columns.map { cell(row = row, column = it) }) }
        return out.toByteArray()
    }
}
