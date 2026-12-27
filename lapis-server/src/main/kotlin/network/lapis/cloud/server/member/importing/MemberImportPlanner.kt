package network.lapis.cloud.server.member.importing

import kotlinx.datetime.LocalDate
import kotlinx.datetime.toKotlinLocalDate
import network.lapis.cloud.server.bootstrap.PreparedMember
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.RegionalChapterTable
import network.lapis.cloud.server.mail.isValidMailboxAddress
import network.lapis.cloud.server.member.LegacyCountryDictionary
import network.lapis.cloud.server.routes.sha256Hex
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.MemberImportDateFormat
import network.lapis.cloud.shared.domain.MemberImportEncoding
import network.lapis.cloud.shared.domain.MemberImportField
import network.lapis.cloud.shared.domain.MemberImportHint
import network.lapis.cloud.shared.domain.MemberImportRowError
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.MemberTitleRules
import network.lapis.cloud.shared.domain.RegionalChapterRules
import org.jetbrains.exposed.v1.jdbc.select
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import kotlin.uuid.Uuid

/** What the database contributes to a plan; read once per check / apply. */
internal data class ImportContext(
    val existingEmails: Set<String>,
    val existingExternalRefs: Set<String>,
    val chaptersByNameKey: Map<String, Uuid>,
    /** `lower(display name)` to birth date of existing members, for the non-blocking duplicate hint. */
    val existingNameBirthdays: Set<Pair<String, LocalDate>>,
    val today: LocalDate,
)

/** Call inside an open transaction. */
internal fun loadImportContext(): ImportContext {
    val emails = HashSet<String>()
    val externalRefs = HashSet<String>()
    val nameBirthdays = HashSet<Pair<String, LocalDate>>()
    MemberTable
        .select(MemberTable.email, MemberTable.externalReference, MemberTable.displayName, MemberTable.dateOfBirth)
        .forEach { row ->
            emails += MemberImportRowRules.normalizeEmail(row[MemberTable.email])
            row[MemberTable.externalReference]?.let { externalRefs += it }
            row[MemberTable.dateOfBirth]?.let { nameBirthdays += row[MemberTable.displayName].trim().lowercase() to it }
        }
    val chapters =
        RegionalChapterTable
            .select(RegionalChapterTable.id, RegionalChapterTable.nameKey)
            .associate { it[RegionalChapterTable.nameKey] to it[RegionalChapterTable.id] }
    return ImportContext(
        existingEmails = emails,
        existingExternalRefs = externalRefs,
        chaptersByNameKey = chapters,
        existingNameBirthdays = nameBirthdays,
        today = OrganizationTimeZone.dateOf(DbClock.nowLocalDateTime()),
    )
}

internal sealed interface PlannedRow {
    val recordNumber: Int
    val displayName: String
    val email: String

    data class Create(
        val prepared: PreparedMember,
        val chapterId: Uuid?,
        val hints: List<MemberImportHint>,
    ) : PlannedRow {
        override val recordNumber: Int get() = prepared.recordNumber
        override val displayName: String get() = prepared.displayName
        override val email: String get() = prepared.email
    }

    data class Skip(
        override val recordNumber: Int,
        override val displayName: String,
        override val email: String,
        val reason: MemberImportRowError,
        val column: MemberImportField? = null,
    ) : PlannedRow
}

internal data class MemberImportPlan(
    val rows: List<PlannedRow>,
    val planToken: String,
    val chaptersExist: Boolean,
) {
    val creates: List<PlannedRow.Create> get() = rows.filterIsInstance<PlannedRow.Create>()
    val skippedCount: Int get() = rows.size - creates.size

    fun createdByStatus(): Map<MemberStatus, Int> =
        creates
            .groupingBy { it.prepared.status }
            .eachCount()

    fun withoutChapterCount(): Int = creates.count { it.chapterId == null }
}

private val DATE_FORMATS: Map<MemberImportDateFormat, DateTimeFormatter> =
    mapOf(
        MemberImportDateFormat.DMY_DOT to "d.M.uuuu",
        MemberImportDateFormat.ISO to "uuuu-MM-dd",
        MemberImportDateFormat.DMY_SLASH to "d/M/uuuu",
    ).mapValues { DateTimeFormatter.ofPattern(it.value).withResolverStyle(ResolverStyle.STRICT) }

/** `null` = blank or unparseable; the caller distinguishes the two. */
internal fun parseImportDate(
    raw: String,
    format: MemberImportDateFormat,
): LocalDate? =
    try {
        java.time.LocalDate
            .parse(raw.trim(), DATE_FORMATS.getValue(format))
            .takeIf { it.year in MIN_YEAR..MAX_YEAR }
            ?.toKotlinLocalDate()
    } catch (e: DateTimeParseException) {
        null
    }

private const val MIN_YEAR = 1800
private const val MAX_YEAR = 9999

private val DB_COLUMN_TO_FIELD: Map<String, MemberImportField> =
    mapOf(
        "display_name" to MemberImportField.FULL_NAME,
        "email" to MemberImportField.EMAIL,
        "street" to MemberImportField.STREET,
        "postal_code" to MemberImportField.POSTAL_CODE,
        "city" to MemberImportField.CITY,
        "country" to MemberImportField.COUNTRY,
        "nationality" to MemberImportField.NATIONALITY,
        "external_reference" to MemberImportField.EXTERNAL_REFERENCE,
    )

/**
 * THE single decision point on chapter enforcement (open question Q16): a row without a resolvable chapter is created without one, as the PdV
 * CLI does, even while `RegionalChapterEnforcementConfig` would require a chapter for an activation in the UI.
 */
private fun chapterFor(
    raw: String,
    ctx: ImportContext,
): Pair<Uuid?, MemberImportRowError?> {
    if (raw.isBlank()) return null to null
    val id = ctx.chaptersByNameKey[RegionalChapterRules.nameKey(RegionalChapterRules.normalizeName(raw))]
    return if (id == null) null to MemberImportRowError.UNKNOWN_REGIONAL_CHAPTER else id to null
}

/** Pure. [fileHash], [separator] and the decoded [encoding] tie the plan token to the uploaded bytes and to how they were read. */
internal fun planImport(
    table: ParsedTable,
    mapping: ValidatedMapping,
    ctx: ImportContext,
    fileHash: String,
    separator: Char,
    encoding: MemberImportEncoding,
): MemberImportPlan {
    val seenEmails = HashSet<String>()
    val seenExternalRefs = HashSet<String>()
    val rows =
        table.rows.map {
            planRow(
                record = it,
                headerCount = table.headers.size,
                mapping = mapping,
                ctx = ctx,
                seenEmails = seenEmails,
                seenExternalRefs = seenExternalRefs,
            )
        }
    return MemberImportPlan(
        rows = rows,
        planToken = planToken(fileHash = fileHash, separator = separator, encoding = encoding, mapping = mapping, rows = rows),
        chaptersExist = ctx.chaptersByNameKey.isNotEmpty(),
    )
}

private fun planRow(
    record: ImportRecord,
    headerCount: Int,
    mapping: ValidatedMapping,
    ctx: ImportContext,
    seenEmails: MutableSet<String>,
    seenExternalRefs: MutableSet<String>,
): PlannedRow {
    fun cell(field: MemberImportField): String = mapping.columns[field]?.let { record.cells.getOrNull(it) }.orEmpty()

    val displayName =
        cell(MemberImportField.FULL_NAME).trim().ifEmpty {
            MemberImportRowRules.deriveDisplayName(
                firstName = cell(MemberImportField.FIRST_NAME),
                nameAffix = cell(MemberImportField.NAME_AFFIX),
                lastName = cell(MemberImportField.LAST_NAME),
                company = cell(MemberImportField.COMPANY),
            )
        }
    val email = MemberImportRowRules.normalizeEmail(cell(MemberImportField.EMAIL))

    fun skip(
        reason: MemberImportRowError,
        column: MemberImportField? = null,
    ) = PlannedRow.Skip(
        recordNumber = record.recordNumber,
        displayName = displayName.take(REPORT_CHARS),
        email = email.take(REPORT_CHARS),
        reason = reason,
        column = column,
    )

    // A line break inside a single-line value is a control character for this purpose as well.
    val mapped = mapping.columns.values.map { record.cells.getOrElse(it) { "" } }
    if (MemberImportRowRules.containsControlCharacter(mapped) || mapped.any { value -> value.trim().any { it.isISOControl() } }) {
        return skip(MemberImportRowError.CONTROL_CHARACTER)
    }
    if (record.cells.size != headerCount) return skip(MemberImportRowError.WRONG_COLUMN_COUNT)

    val status =
        mapping.statusForAllRows
            ?: mapping.statusValues[statusKey(cell(MemberImportField.STATUS))]
            ?: return skip(MemberImportRowError.STATUS_NOT_MAPPED, MemberImportField.STATUS)

    if (email.isEmpty()) return skip(MemberImportRowError.MISSING_EMAIL, MemberImportField.EMAIL)
    if (!isValidMailboxAddress(email)) return skip(MemberImportRowError.INVALID_EMAIL, MemberImportField.EMAIL)
    if (!seenEmails.add(email)) return skip(MemberImportRowError.DUPLICATE_EMAIL_IN_FILE, MemberImportField.EMAIL)
    val externalReference = cell(MemberImportField.EXTERNAL_REFERENCE).trim().ifEmpty { null }
    if (externalReference != null && !seenExternalRefs.add(externalReference)) {
        return skip(MemberImportRowError.DUPLICATE_EXTERNAL_REF_IN_FILE, MemberImportField.EXTERNAL_REFERENCE)
    }
    if (externalReference != null && externalReference in ctx.existingExternalRefs) {
        return skip(MemberImportRowError.ALREADY_PRESENT_EXTERNAL_REF, MemberImportField.EXTERNAL_REFERENCE)
    }
    if (email in ctx.existingEmails) return skip(MemberImportRowError.ALREADY_PRESENT_EMAIL, MemberImportField.EMAIL)

    val joinedRaw = cell(MemberImportField.JOINED_AT).trim()
    if (joinedRaw.isEmpty()) return skip(MemberImportRowError.MISSING_JOINED_AT, MemberImportField.JOINED_AT)
    val joinedAt =
        parseImportDate(raw = joinedRaw, format = mapping.dateFormat)
            ?: return skip(MemberImportRowError.UNPARSEABLE_JOINED_AT, MemberImportField.JOINED_AT)
    if (joinedAt > ctx.today) return skip(MemberImportRowError.JOINED_AT_IN_FUTURE, MemberImportField.JOINED_AT)

    val birthRaw = cell(MemberImportField.DATE_OF_BIRTH).trim()
    val dateOfBirth =
        if (birthRaw.isEmpty()) {
            null
        } else {
            parseImportDate(raw = birthRaw, format = mapping.dateFormat)
                ?: return skip(MemberImportRowError.UNPARSEABLE_DATE_OF_BIRTH, MemberImportField.DATE_OF_BIRTH)
        }
    if (dateOfBirth != null && dateOfBirth > ctx.today) {
        return skip(MemberImportRowError.DATE_OF_BIRTH_IN_FUTURE, MemberImportField.DATE_OF_BIRTH)
    }

    if (displayName.isBlank()) return skip(MemberImportRowError.DISPLAY_NAME_BLANK)

    val title = MemberTitleRules.normalize(cell(MemberImportField.TITLE))
    if (MemberTitleRules.violation(title) != null) return skip(MemberImportRowError.FIELD_TOO_LONG, MemberImportField.TITLE)
    val street =
        MemberImportRowRules
            .combineStreet(street = cell(MemberImportField.STREET), houseNumber = cell(MemberImportField.HOUSE_NUMBER))
            .ifEmpty { null }
    val postalCode = cell(MemberImportField.POSTAL_CODE).trim().ifEmpty { null }
    val city = cell(MemberImportField.CITY).trim().ifEmpty { null }
    val country = cell(MemberImportField.COUNTRY).trim().ifEmpty { null }
    val nationality = cell(MemberImportField.NATIONALITY).trim().ifEmpty { null }
    MemberImportRowRules
        .firstTooLongColumn(
            displayName = displayName,
            email = email,
            street = street,
            postalCode = postalCode,
            city = city,
            country = country,
            nationality = nationality,
            externalReference = externalReference,
        )?.let { return skip(MemberImportRowError.FIELD_TOO_LONG, DB_COLUMN_TO_FIELD[it]) }

    val (chapterId, chapterError) = chapterFor(raw = cell(MemberImportField.REGIONAL_CHAPTER), ctx = ctx)
    if (chapterError != null) return skip(chapterError, MemberImportField.REGIONAL_CHAPTER)

    val hints = mutableListOf<MemberImportHint>()
    val countryKnown = LegacyCountryDictionary.resolveCountry(country) is LegacyCountryDictionary.Resolution.Recognised
    val nationalityKnown = LegacyCountryDictionary.resolveNationality(nationality) is LegacyCountryDictionary.Resolution.Recognised
    if (country != null && !countryKnown) hints += MemberImportHint.COUNTRY_NOT_RECOGNISED
    if (nationality != null && !nationalityKnown) hints += MemberImportHint.NATIONALITY_NOT_RECOGNISED
    if (dateOfBirth != null && (displayName.trim().lowercase() to dateOfBirth) in ctx.existingNameBirthdays) {
        hints += MemberImportHint.POSSIBLE_DUPLICATE_NAME_AND_BIRTHDATE
    }
    if (status !in MemberStatusSets.KEYCLOAK_AUTO_LINK_BLOCKED) hints += MemberImportHint.CAN_SIGN_IN_LATER

    return PlannedRow.Create(
        prepared =
            PreparedMember(
                recordNumber = record.recordNumber,
                externalReference = externalReference,
                displayName = displayName,
                email = email,
                status = status,
                sourceStatus = statusKey(cell(MemberImportField.STATUS)),
                joinedAt = joinedAt,
                street = street,
                postalCode = postalCode,
                city = city,
                // An unrecognised text is not stored by the web import (N3); the field stays empty.
                country = country.takeIf { countryKnown },
                dateOfBirth = dateOfBirth,
                nationality = nationality.takeIf { nationalityKnown },
                title = title,
            ),
        chapterId = chapterId,
        hints = hints,
    )
}

private const val REPORT_CHARS = 200

/**
 * Ties an apply to exactly what the user saw: the file bytes, how they were read (separator, decoded encoding), the mapping and every row's
 * outcome (which includes the database state).
 */
private fun planToken(
    fileHash: String,
    separator: Char,
    encoding: MemberImportEncoding,
    mapping: ValidatedMapping,
    rows: List<PlannedRow>,
): String {
    val canonical =
        buildString {
            append(fileHash).append('\n')
            append(separator.code).append('|').append(encoding.name).append('\n')
            mapping.columns.toSortedMap().forEach { (field, index) -> append(field.name).append('=').append(index).append(';') }
            append('\n')
            mapping.statusValues.toSortedMap().forEach { (value, status) ->
                append(value.length)
                    .append(':')
                    .append(value)
                    .append('=')
                    .append(status?.name)
                    .append(';')
            }
            append('\n')
                .append(mapping.statusForAllRows?.name)
                .append('|')
                .append(mapping.dateFormat.name)
                .append('\n')
            rows.forEach { row ->
                append(row.recordNumber).append(':')
                when (row) {
                    is PlannedRow.Create -> append("C:").append(row.prepared.status.name).append(':').append(row.chapterId)
                    is PlannedRow.Skip -> append(row.reason.name)
                }
                append('\n')
            }
        }
    return sha256Hex(canonical.toByteArray(Charsets.UTF_8))
}
