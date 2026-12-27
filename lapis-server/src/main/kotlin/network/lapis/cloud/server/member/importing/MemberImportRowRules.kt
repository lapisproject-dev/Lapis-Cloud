package network.lapis.cloud.server.member.importing

import network.lapis.cloud.server.rpc.MEMBER_DISPLAY_NAME_MAX_LENGTH
import network.lapis.cloud.server.rpc.MEMBER_EMAIL_MAX_LENGTH

/**
 * Pure row rules shared by the PdV CLI (`bootstrap/MemberCsvImport`) and the web importer, so both treat a row the same way. Target widths
 * mirror the member columns; a violation skips the row, never truncates.
 */
internal object MemberImportRowRules {
    private val fieldMaxLengths: Map<String, Int> =
        mapOf(
            "display_name" to MEMBER_DISPLAY_NAME_MAX_LENGTH,
            "email" to MEMBER_EMAIL_MAX_LENGTH,
            "street" to 200,
            "postal_code" to 20,
            "city" to 200,
            "country" to 100,
            "nationality" to 100,
            "external_reference" to 50,
        )

    /** `true` if any field holds a raw C0 or DEL control character other than TAB, LF and CR (a NUL byte would crash the insert). */
    fun containsControlCharacter(fields: List<String>): Boolean =
        fields.any { field -> field.any { c -> (c.code in 0x00..0x1F || c.code == 0x7F) && c != '\t' && c != '\n' && c != '\r' } }

    /** The stored and compared form of an address; the database UNIQUE is case-sensitive, so every comparison uses this. */
    fun normalizeEmail(raw: String): String = raw.trim().lowercase()

    /** `First Affix Last`, skipping blank parts; the company if all three are blank; `""` if that is blank too. */
    fun deriveDisplayName(
        firstName: String,
        nameAffix: String,
        lastName: String,
        company: String,
    ): String =
        listOf(firstName, nameAffix, lastName)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .ifBlank { company.trim() }

    /** `Street HouseNumber`, never a doubled space. */
    fun combineStreet(
        street: String,
        houseNumber: String,
    ): String =
        listOf(street.trim(), houseNumber.trim())
            .filter { it.isNotEmpty() }
            .joinToString(" ")

    /** The first target column (database name) whose value is too long, or `null`. */
    fun firstTooLongColumn(
        displayName: String,
        email: String,
        street: String?,
        postalCode: String?,
        city: String?,
        country: String?,
        nationality: String?,
        externalReference: String?,
    ): String? =
        listOf(
            "display_name" to displayName,
            "email" to email,
            "street" to street,
            "postal_code" to postalCode,
            "city" to city,
            "country" to country,
            "nationality" to nationality,
            "external_reference" to externalReference,
        ).firstOrNull { (column, value) -> value != null && value.length > fieldMaxLengths.getValue(column) }?.first
}
