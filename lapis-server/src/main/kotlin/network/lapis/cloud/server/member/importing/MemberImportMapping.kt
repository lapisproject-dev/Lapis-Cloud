package network.lapis.cloud.server.member.importing

import network.lapis.cloud.shared.domain.MemberImportDateFormat
import network.lapis.cloud.shared.domain.MemberImportErrorCode
import network.lapis.cloud.shared.domain.MemberImportField
import network.lapis.cloud.shared.domain.MemberImportLimits
import network.lapis.cloud.shared.domain.MemberImportMappingDto
import network.lapis.cloud.shared.domain.MemberImportTargetStatuses
import network.lapis.cloud.shared.domain.MemberStatus

/** How a raw status cell is keyed, in the analysis answer, in the mapping and in the planner -- one function, so they cannot diverge. */
internal fun statusKey(raw: String): String = raw.trim().take(STATUS_KEY_CHARS)

private const val STATUS_KEY_CHARS = 40

// German labels, the headers of the own export and the headers of the PdV CLI export. Nothing is guessed beyond that.
private val HEADER_SYNONYMS: Map<MemberImportField, List<String>> =
    mapOf(
        MemberImportField.FIRST_NAME to listOf("vorname"),
        MemberImportField.LAST_NAME to listOf("nachname"),
        MemberImportField.NAME_AFFIX to listOf("namenszusatz"),
        MemberImportField.FULL_NAME to listOf("name", "anzeigename"),
        MemberImportField.COMPANY to listOf("firma"),
        MemberImportField.TITLE to listOf("titel"),
        MemberImportField.EMAIL to listOf("e-mail", "email", "email 1", "e-mail-adresse"),
        MemberImportField.STATUS to listOf("status"),
        MemberImportField.JOINED_AT to listOf("eintrittsdatum", "beitrittsdatum", "eintritt", "beigetreten am"),
        MemberImportField.DATE_OF_BIRTH to listOf("geburtstag", "geburtsdatum"),
        MemberImportField.STREET to listOf("straße", "strasse"),
        MemberImportField.HOUSE_NUMBER to listOf("hausnummer"),
        MemberImportField.POSTAL_CODE to listOf("postleitzahl", "plz"),
        MemberImportField.CITY to listOf("ort"),
        MemberImportField.COUNTRY to listOf("land"),
        MemberImportField.NATIONALITY to listOf("staatsangehörigkeit", "staatsangehoerigkeit"),
        MemberImportField.EXTERNAL_REFERENCE to listOf("personennummer", "externe referenz"),
        MemberImportField.REGIONAL_CHAPTER to listOf("landesverband"),
    )

internal fun suggestMapping(headers: List<String>): Map<MemberImportField, Int> {
    val byName = headers.withIndex().filter { it.value.isNotEmpty() }.associate { it.value.trim().lowercase() to it.index }
    return HEADER_SYNONYMS
        .mapNotNull { (field, names) -> names.firstNotNullOfOrNull { byName[it] }?.let { field to it } }
        .toMap()
}

private val STATUS_SYNONYMS: Map<String, MemberStatus> =
    mapOf(
        "mitglied" to MemberStatus.ACTIVE,
        "neumitglied" to MemberStatus.ACTIVE,
        "aktiv" to MemberStatus.ACTIVE,
        "ausgetreten" to MemberStatus.WITHDRAWN,
        "gekündigt" to MemberStatus.WITHDRAWN,
        "gekuendigt" to MemberStatus.WITHDRAWN,
        "spender" to MemberStatus.DONOR,
        "förderer" to MemberStatus.DONOR,
        "foerderer" to MemberStatus.DONOR,
        "freund" to MemberStatus.FRIEND,
    )

/** Synonyms only; anything else is `null` = "do not take over these rows" until the user chooses. */
internal fun suggestStatusValue(raw: String): MemberStatus? = STATUS_SYNONYMS[raw.trim().lowercase()]

internal data class ValidatedMapping(
    val columns: Map<MemberImportField, Int>,
    val statusValues: Map<String, MemberStatus?>,
    val statusForAllRows: MemberStatus?,
    val dateFormat: MemberImportDateFormat,
)

/** A refused mapping: [code] is MAPPING_INCOMPLETE, MAPPING_INVALID or TOO_MANY_STATUS_VALUES. */
internal class MemberImportMappingRejected(
    val code: MemberImportErrorCode,
) : RuntimeException("member import mapping rejected: $code")

internal fun parseSeparator(raw: String): Char =
    raw.singleOrNull()?.takeIf { it == ';' || it == ',' || it == '\t' }
        ?: throw MemberImportMappingRejected(MemberImportErrorCode.MAPPING_INVALID)

internal fun validateMapping(
    dto: MemberImportMappingDto,
    table: ParsedTable,
): ValidatedMapping {
    fun invalid(): Nothing = throw MemberImportMappingRejected(MemberImportErrorCode.MAPPING_INVALID)

    fun incomplete(): Nothing = throw MemberImportMappingRejected(MemberImportErrorCode.MAPPING_INCOMPLETE)
    val indexes = dto.columns.values
    if (indexes.any { it < 0 || it >= table.headers.size } || indexes.size != indexes.toSet().size) invalid()
    val targets = dto.statusValues.values.filterNotNull() + listOfNotNull(dto.statusForAllRows)
    if (targets.any { it !in MemberImportTargetStatuses.ALL }) invalid()

    val columns = dto.columns
    if (MemberImportField.EMAIL !in columns || MemberImportField.JOINED_AT !in columns) incomplete()
    val hasName =
        listOf(MemberImportField.FULL_NAME, MemberImportField.FIRST_NAME, MemberImportField.LAST_NAME, MemberImportField.COMPANY)
            .any { it in columns }
    if (!hasName) incomplete()

    val statusColumn = columns[MemberImportField.STATUS]
    if (statusColumn == null) {
        if (dto.statusForAllRows == null) incomplete()
    } else {
        if (dto.statusForAllRows != null) invalid()
        val distinct = HashSet<String>()
        for (record in table.rows) {
            distinct += statusKey(record.cells.getOrElse(statusColumn) { "" })
            if (distinct.size > MemberImportLimits.MAX_STATUS_VALUES) {
                throw MemberImportMappingRejected(MemberImportErrorCode.TOO_MANY_STATUS_VALUES)
            }
        }
        if (!dto.statusValues.keys.containsAll(distinct)) incomplete()
    }
    return ValidatedMapping(
        columns = columns,
        statusValues = dto.statusValues,
        statusForAllRows = dto.statusForAllRows,
        dateFormat = dto.dateFormat,
    )
}
