package network.lapis.cloud.shared.domain

import kotlinx.serialization.Serializable

// V1.9.401 -- wire contract of the member CSV import and export (`/api/members/import/analyse|check|apply`, `/api/members/export.csv`).
// These are plain HTTP routes, not Kilua RPC: a file of up to 5 MiB would be escaped four times on the RPC wire.

/** A target field an import column can be mapped to. */
@Serializable
enum class MemberImportField {
    FIRST_NAME,
    LAST_NAME,
    NAME_AFFIX,
    FULL_NAME,
    COMPANY,
    TITLE,
    EMAIL,
    STATUS,
    JOINED_AT,
    DATE_OF_BIRTH,
    STREET,
    HOUSE_NUMBER,
    POSTAL_CODE,
    CITY,
    COUNTRY,
    NATIONALITY,
    EXTERNAL_REFERENCE,
    REGIONAL_CHAPTER,
}

/** Day.month.year, ISO year-month-day, or day/month/year; always strict (an impossible date is an error). */
@Serializable
enum class MemberImportDateFormat { DMY_DOT, ISO, DMY_SLASH }

@Serializable
enum class MemberImportEncoding { UTF_8, WINDOWS_1252 }

/** Why a whole file was refused. */
@Serializable
enum class MemberImportFileError {
    EMPTY,
    FILE_TOO_LARGE,
    XLSX_NOT_SUPPORTED,
    BINARY,
    UNSUPPORTED_ENCODING,
    TOO_MANY_ROWS,
    TOO_MANY_COLUMNS,
    FIELD_TOO_LONG,
    DUPLICATE_HEADER,
    UNTERMINATED_QUOTE,
}

/** Why one data row is not taken over. Value-free: never carries cell content. */
@Serializable
enum class MemberImportRowError {
    CONTROL_CHARACTER,
    WRONG_COLUMN_COUNT,
    FIELD_TOO_LONG,
    MISSING_EMAIL,
    INVALID_EMAIL,
    DUPLICATE_EMAIL_IN_FILE,
    DUPLICATE_EXTERNAL_REF_IN_FILE,
    ALREADY_PRESENT_EMAIL,
    ALREADY_PRESENT_EXTERNAL_REF,
    STATUS_NOT_MAPPED,
    MISSING_JOINED_AT,
    UNPARSEABLE_JOINED_AT,
    JOINED_AT_IN_FUTURE,
    UNPARSEABLE_DATE_OF_BIRTH,
    DATE_OF_BIRTH_IN_FUTURE,
    DISPLAY_NAME_BLANK,
    UNKNOWN_REGIONAL_CHAPTER,
}

/** A non-blocking note on a row that is still taken over. */
@Serializable
enum class MemberImportHint {
    COUNTRY_NOT_RECOGNISED,
    NATIONALITY_NOT_RECOGNISED,
    POSSIBLE_DUPLICATE_NAME_AND_BIRTHDATE,
    CAN_SIGN_IN_LATER,
}

@Serializable
enum class MemberImportErrorCode {
    FILE,
    MAPPING_INCOMPLETE,
    MAPPING_INVALID,
    TOO_MANY_STATUS_VALUES,
    PLAN_CHANGED,
    NOTHING_TO_IMPORT,
    WRITE_FAILED,
    RATE_LIMITED,
    FORBIDDEN,
    BAD_REQUEST,
}

@Serializable
enum class MemberImportPhase { ANALYSE, CHECK, APPLY }

/** Error body of the three import routes; never echoes input. */
@Serializable
data class MemberImportErrorDto(
    val code: MemberImportErrorCode,
    val phase: MemberImportPhase? = null,
    val fileError: MemberImportFileError? = null,
)

/** The statuses an import may create. Never DECEASED, APPLICATION, REJECTED or GUEST. */
object MemberImportTargetStatuses {
    val ALL: List<MemberStatus> = listOf(MemberStatus.ACTIVE, MemberStatus.FRIEND, MemberStatus.DONOR, MemberStatus.WITHDRAWN)
}

/**
 * [columns] maps a target field to a 0-based column index. [statusValues] maps each distinct value of the status column (trimmed) to a
 * status, `null` meaning "do not take over these rows". [statusForAllRows] is used when no STATUS column is mapped.
 */
@Serializable
data class MemberImportMappingDto(
    val columns: Map<MemberImportField, Int>,
    val statusValues: Map<String, MemberStatus?> = emptyMap(),
    val statusForAllRows: MemberStatus? = null,
    val dateFormat: MemberImportDateFormat = MemberImportDateFormat.DMY_DOT,
    val separator: String = ";",
    val encoding: MemberImportEncoding? = null,
)

@Serializable
data class MemberImportAnalysisDto(
    val headers: List<String>,
    val rowCount: Int,
    val separator: String,
    val encoding: MemberImportEncoding,
    /** `true` if UTF-8 decoding failed and the file was read as Windows-1252. */
    val encodingGuessed: Boolean,
    val suggestedMapping: Map<MemberImportField, Int>,
    /** Distinct trimmed values per column index, only for columns with at most [MemberImportLimits.MAX_STATUS_VALUES] distinct values. */
    val columnValues: Map<Int, List<String>>,
    val suggestedStatusValues: Map<String, MemberStatus>,
)

@Serializable
data class MemberImportRowResultDto(
    val recordNumber: Int,
    val create: Boolean,
    val displayName: String,
    val email: String,
    val status: MemberStatus? = null,
    val error: MemberImportRowError? = null,
    val column: MemberImportField? = null,
    val hints: List<MemberImportHint> = emptyList(),
)

@Serializable
data class MemberImportCheckDto(
    val rows: List<MemberImportRowResultDto>,
    val createCount: Int,
    val skipCount: Int,
    val createdByStatus: Map<MemberStatus, Int>,
    val withoutChapterCount: Int,
    val canSignInLaterCount: Int,
    val chaptersExist: Boolean,
    val planToken: String,
)

@Serializable
data class MemberImportApplyResultDto(
    val createdCount: Int,
    val skippedCount: Int,
    val createdByStatus: Map<MemberStatus, Int>,
    val withoutChapterCount: Int,
)

/** Limits shared by server and client texts. */
object MemberImportLimits {
    const val MAX_BYTES: Long = 5L * 1024 * 1024
    const val MAX_ROWS = 10_000
    const val MAX_COLUMNS = 60
    const val MAX_FIELD_CHARS = 1_000
    const val MAX_STATUS_VALUES = 50
    const val MAX_HEADER_CHARS = 200
}

/** A column of the member export. There is deliberately no bank, password, token, login, photo or biography column. */
@Serializable
enum class MemberExportColumn {
    DISPLAY_NAME,
    EMAIL,
    STATUS,
    JOINED_AT,
    REGIONAL_CHAPTER,
    TITLE,
    MEMBERSHIP_TIER,
    EXTERNAL_REFERENCE,
    COUNTRY,
    FOUNDING_MEMBER,
    DATE_OF_DEATH,
    ROLE,
    STREET,
    POSTAL_CODE,
    CITY,
}

/** The one rule, used by the server (authority) and the client (checkbox list), for which columns a caller may export. */
object MemberExportColumns {
    val DEFAULT: List<MemberExportColumn> =
        listOf(
            MemberExportColumn.DISPLAY_NAME,
            MemberExportColumn.EMAIL,
            MemberExportColumn.STATUS,
            MemberExportColumn.JOINED_AT,
            MemberExportColumn.REGIONAL_CHAPTER,
        )

    val ADDRESS: List<MemberExportColumn> = listOf(MemberExportColumn.STREET, MemberExportColumn.POSTAL_CODE, MemberExportColumn.CITY)

    const val MAX_ROWS = 10_000

    const val MAX_HEADER_LABEL_CHARS = 60

    /**
     * [privileged] = BOARD or ADMIN; [chapterScoped] = a regional chapter officer (who is never privileged). A TREASURER is neither.
     */
    fun allowed(
        privileged: Boolean,
        chapterScoped: Boolean,
    ): List<MemberExportColumn> =
        MemberExportColumn.entries.filter { column ->
            when (column) {
                MemberExportColumn.ROLE,
                MemberExportColumn.MEMBERSHIP_TIER,
                MemberExportColumn.EXTERNAL_REFERENCE,
                MemberExportColumn.DATE_OF_DEATH,
                -> !chapterScoped
                MemberExportColumn.COUNTRY,
                MemberExportColumn.STREET,
                MemberExportColumn.POSTAL_CODE,
                MemberExportColumn.CITY,
                -> privileged && !chapterScoped
                else -> true
            }
        }
}

/**
 * Body of `POST /api/members/export.csv`. [query] is the list filter (its paging fields are ignored), [columns] the chosen columns in file
 * order, [includeAddress] adds the address columns. [headerLabels] are the translated column titles; the server validates them.
 */
@Serializable
data class MemberExportRequestDto(
    val query: MemberAdminQuery = MemberAdminQuery(),
    val columns: List<MemberExportColumn> = MemberExportColumns.DEFAULT,
    val includeAddress: Boolean = false,
    val headerLabels: Map<MemberExportColumn, String> = emptyMap(),
)
