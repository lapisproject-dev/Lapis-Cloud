package network.lapis.cloud.server.member.importing

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.domain.MemberImportDateFormat
import network.lapis.cloud.shared.domain.MemberImportEncoding
import network.lapis.cloud.shared.domain.MemberImportErrorCode
import network.lapis.cloud.shared.domain.MemberImportField
import network.lapis.cloud.shared.domain.MemberImportHint
import network.lapis.cloud.shared.domain.MemberImportMappingDto
import network.lapis.cloud.shared.domain.MemberImportRowError
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MemberStatusSets
import kotlin.uuid.Uuid

private val HEADERS =
    listOf("Vorname", "Nachname", "E-Mail", "Status", "Eintrittsdatum", "Geburtsdatum", "Landesverband", "Personennummer", "Land")

private val CHAPTER = Uuid.random()

private fun context(
    emails: Set<String> = emptySet(),
    references: Set<String> = emptySet(),
    birthdays: Set<Pair<String, LocalDate>> = emptySet(),
) = ImportContext(
    existingEmails = emails,
    existingExternalRefs = references,
    chaptersByNameKey = mapOf("nord" to CHAPTER),
    existingNameBirthdays = birthdays,
    today = LocalDate(2026, 6, 1),
)

private fun row(
    first: String = "Erika",
    last: String = "Muster",
    email: String = "erika@example.org",
    status: String = "Mitglied",
    joined: String = "1.2.2020",
    birth: String = "",
    chapter: String = "",
    reference: String = "",
    country: String = "",
) = listOf(first, last, email, status, joined, birth, chapter, reference, country)

private fun table(vararg rows: List<String>) =
    ParsedTable(
        headers = HEADERS,
        rows =
            rows.mapIndexed { index, cells ->
                ImportRecord(
                    recordNumber =
                        index + 1,
                    cells = cells,
                )
            },
    )

private val MAPPING =
    MemberImportMappingDto(
        columns = suggestMapping(HEADERS),
        statusValues = mapOf("Mitglied" to MemberStatus.ACTIVE, "Freund" to MemberStatus.FRIEND, "Weg" to null),
    )

private fun plan(
    vararg rows: List<String>,
    ctx: ImportContext = context(),
    dto: MemberImportMappingDto = MAPPING,
    separator: Char = ';',
    encoding: MemberImportEncoding = MemberImportEncoding.UTF_8,
): MemberImportPlan {
    val table = table(*rows)
    val values = table.rows.map { statusKey(it.cells.getOrElse(3) { "" }) }.associateWith { suggestStatusValue(it) }
    val complete = dto.copy(statusValues = values + dto.statusValues)
    return planImport(
        table = table,
        mapping = validateMapping(dto = complete, table = table),
        ctx = ctx,
        fileHash = "file-hash",
        separator = separator,
        encoding = encoding,
    )
}

private fun MemberImportPlan.errors(): List<MemberImportRowError?> = rows.map { (it as? PlannedRow.Skip)?.reason }

private fun mappingCode(
    dto: MemberImportMappingDto,
    table: ParsedTable = table(row()),
): MemberImportErrorCode = shouldThrow<MemberImportMappingRejected> { validateMapping(dto = dto, table = table) }.code

/** V1.9.401 -- mapping validation and the row rules of the web import (pure). */
class MemberImportPlannerTest :
    FunSpec({
        test("the own German headers and the PdV CLI headers are recognised") {
            suggestMapping(HEADERS)[MemberImportField.EMAIL] shouldBe 2
            suggestMapping(listOf("Personennummer", "EMail 1", "Eintrittsdatum", "Strasse", "Staatsangehoerigkeit")) shouldBe
                mapOf(
                    MemberImportField.EXTERNAL_REFERENCE to 0,
                    MemberImportField.EMAIL to 1,
                    MemberImportField.JOINED_AT to 2,
                    MemberImportField.STREET to 3,
                    MemberImportField.NATIONALITY to 4,
                )
        }

        test("e-mail, joining date, a name and a status are required; a status column needs every value") {
            val columns = MAPPING.columns
            mappingCode(dto = MemberImportMappingDto(columns = columns - MemberImportField.STATUS)) shouldBe
                MemberImportErrorCode.MAPPING_INCOMPLETE
            mappingCode(
                dto = MemberImportMappingDto(columns = columns - MemberImportField.EMAIL, statusValues = MAPPING.statusValues),
            ) shouldBe
                MemberImportErrorCode.MAPPING_INCOMPLETE
            mappingCode(
                dto = MemberImportMappingDto(columns = columns - MemberImportField.JOINED_AT, statusValues = MAPPING.statusValues),
            ) shouldBe MemberImportErrorCode.MAPPING_INCOMPLETE
            mappingCode(dto = MemberImportMappingDto(columns = columns)) shouldBe MemberImportErrorCode.MAPPING_INCOMPLETE
        }

        test("forbidden target statuses, double or out-of-range columns and 51 status values are refused") {
            listOf(MemberStatus.DECEASED, MemberStatus.GUEST, MemberStatus.APPLICATION, MemberStatus.REJECTED).forEach { status ->
                mappingCode(
                    dto = MemberImportMappingDto(columns = MAPPING.columns - MemberImportField.STATUS, statusForAllRows = status),
                ) shouldBe MemberImportErrorCode.MAPPING_INVALID
            }
            mappingCode(dto = MAPPING.copy(columns = MAPPING.columns + (MemberImportField.TITLE to 2))) shouldBe
                MemberImportErrorCode.MAPPING_INVALID
            mappingCode(dto = MAPPING.copy(columns = MAPPING.columns + (MemberImportField.TITLE to 99))) shouldBe
                MemberImportErrorCode.MAPPING_INVALID
            mappingCode(dto = MAPPING, table = table(*Array(51) { row(status = "s$it") })) shouldBe
                MemberImportErrorCode.TOO_MANY_STATUS_VALUES
        }

        test("date formats are strict") {
            parseImportDate(raw = "1.2.1985", format = MemberImportDateFormat.DMY_DOT) shouldBe LocalDate(1985, 2, 1)
            parseImportDate(raw = "31.02.2020", format = MemberImportDateFormat.DMY_DOT) shouldBe null
            parseImportDate(raw = "2020-12-31", format = MemberImportDateFormat.ISO) shouldBe LocalDate(2020, 12, 31)
            parseImportDate(raw = "31/12/2020", format = MemberImportDateFormat.DMY_SLASH) shouldBe LocalDate(2020, 12, 31)
            parseImportDate(raw = "31.12.20", format = MemberImportDateFormat.DMY_DOT) shouldBe null
        }

        test("every row error") {
            val result =
                plan(
                    row(email = ""),
                    row(email = "not-an-address"),
                    row(email = "a@example.org"),
                    row(email = " A@Example.org "),
                    row(email = "b@example.org", reference = "R1"),
                    row(email = "c@example.org", reference = "R1"),
                    row(email = "old@example.org"),
                    row(email = "d@example.org", reference = "OLD"),
                    row(email = "e@example.org", status = "Weg"),
                    row(email = "f@example.org", joined = ""),
                    row(email = "g@example.org", joined = "31.02.2020"),
                    row(email = "h@example.org", joined = "1.1.2030"),
                    row(email = "i@example.org", birth = "x"),
                    row(email = "j@example.org", birth = "1.1.2030"),
                    row(email = "k@example.org", first = "", last = ""),
                    row(email = "l@example.org", chapter = "Süd"),
                    row(email = "m@example.org", first = "a\u0001b"),
                    listOf("too", "short"),
                    row(email = "n@example.org", first = "x".repeat(201)),
                    ctx = context(emails = setOf("old@example.org"), references = setOf("OLD")),
                )
            result.errors() shouldBe
                listOf(
                    MemberImportRowError.MISSING_EMAIL,
                    MemberImportRowError.INVALID_EMAIL,
                    null,
                    MemberImportRowError.DUPLICATE_EMAIL_IN_FILE,
                    null,
                    MemberImportRowError.DUPLICATE_EXTERNAL_REF_IN_FILE,
                    MemberImportRowError.ALREADY_PRESENT_EMAIL,
                    MemberImportRowError.ALREADY_PRESENT_EXTERNAL_REF,
                    MemberImportRowError.STATUS_NOT_MAPPED,
                    MemberImportRowError.MISSING_JOINED_AT,
                    MemberImportRowError.UNPARSEABLE_JOINED_AT,
                    MemberImportRowError.JOINED_AT_IN_FUTURE,
                    MemberImportRowError.UNPARSEABLE_DATE_OF_BIRTH,
                    MemberImportRowError.DATE_OF_BIRTH_IN_FUTURE,
                    MemberImportRowError.DISPLAY_NAME_BLANK,
                    MemberImportRowError.UNKNOWN_REGIONAL_CHAPTER,
                    MemberImportRowError.CONTROL_CHARACTER,
                    MemberImportRowError.WRONG_COLUMN_COUNT,
                    MemberImportRowError.FIELD_TOO_LONG,
                )
        }

        test("hints do not block; an unrecognised country is not stored; a chapter is matched by name") {
            val result =
                plan(
                    row(country = "Atlantis", birth = "3.4.1970", chapter = "  NORD "),
                    ctx = context(birthdays = setOf("erika muster" to LocalDate(1970, 4, 3))),
                )
            val create = result.creates.single()
            create.hints shouldContain MemberImportHint.COUNTRY_NOT_RECOGNISED
            create.hints shouldContain MemberImportHint.POSSIBLE_DUPLICATE_NAME_AND_BIRTHDATE
            create.prepared.country shouldBe null
            create.chapterId shouldBe CHAPTER
        }

        test("the sign-in hint follows exactly MemberStatusSets.KEYCLOAK_AUTO_LINK_BLOCKED") {
            listOf(MemberStatus.ACTIVE, MemberStatus.FRIEND, MemberStatus.DONOR, MemberStatus.WITHDRAWN).forEach { status ->
                val result =
                    plan(
                        row(),
                        dto =
                            MemberImportMappingDto(
                                columns = MAPPING.columns - MemberImportField.STATUS,
                                statusForAllRows = status,
                            ),
                    )
                (MemberImportHint.CAN_SIGN_IN_LATER in result.creates.single().hints) shouldBe
                    (status !in MemberStatusSets.KEYCLOAK_AUTO_LINK_BLOCKED)
            }
        }

        test("the plan token is stable for the same input and changes with the database state") {
            plan(row()).planToken shouldBe plan(row()).planToken
            plan(row()).planToken shouldNotBe plan(row(), ctx = context(emails = setOf("erika@example.org"))).planToken
            // Same bytes and same row outcomes, but read differently: the written values could differ from the report.
            plan(row()).planToken shouldNotBe plan(row(), encoding = MemberImportEncoding.WINDOWS_1252).planToken
            plan(row()).planToken shouldNotBe plan(row(), separator = ',').planToken
        }
    })
