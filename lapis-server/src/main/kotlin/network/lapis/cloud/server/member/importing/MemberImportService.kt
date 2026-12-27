package network.lapis.cloud.server.member.importing

import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.bootstrap.MemberImportWriteException
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.routes.sha256Hex
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZoneRules
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MemberImportAnalysisDto
import network.lapis.cloud.shared.domain.MemberImportApplyResultDto
import network.lapis.cloud.shared.domain.MemberImportCheckDto
import network.lapis.cloud.shared.domain.MemberImportEncoding
import network.lapis.cloud.shared.domain.MemberImportField
import network.lapis.cloud.shared.domain.MemberImportHint
import network.lapis.cloud.shared.domain.MemberImportLimits
import network.lapis.cloud.shared.domain.MemberImportMappingDto
import network.lapis.cloud.shared.domain.MemberImportRowResultDto
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

internal sealed interface ImportApplyOutcome {
    class Done(
        val result: MemberImportApplyResultDto,
    ) : ImportApplyOutcome

    /** The database or the request no longer matches what the user checked; nothing was written. */
    data object PlanChanged : ImportApplyOutcome

    data object NothingToImport : ImportApplyOutcome
}

/** The three steps of the web import. Stateless: the file is sent again with every step and nothing of it is stored on the server. */
internal object MemberImportService {
    fun analyse(
        bytes: ByteArray,
        separator: Char?,
        encoding: MemberImportEncoding?,
    ): MemberImportAnalysisDto {
        val decoded = decodeImportFile(bytes = bytes, requested = encoding)
        val used = separator ?: detectSeparator(decoded.text)
        val table = parseImportTable(text = decoded.text, separator = used)
        val suggested = suggestMapping(table.headers)
        val columnValues = HashMap<Int, List<String>>()
        for (index in table.headers.indices) {
            val distinct = LinkedHashSet<String>()
            for (record in table.rows) {
                distinct += statusKey(record.cells.getOrElse(index) { "" })
                if (distinct.size > MemberImportLimits.MAX_STATUS_VALUES) break
            }
            if (distinct.size <= MemberImportLimits.MAX_STATUS_VALUES) columnValues[index] = distinct.toList()
        }
        val suggestedStatuses =
            columnValues.values
                .flatten()
                .distinct()
                .mapNotNull { value -> suggestStatusValue(value)?.let { value to it } }
                .toMap()
        return MemberImportAnalysisDto(
            headers = table.headers,
            rowCount = table.rows.size,
            separator = used.toString(),
            encoding = decoded.encoding,
            encodingGuessed = decoded.guessed,
            suggestedMapping = suggested,
            columnValues = columnValues,
            suggestedStatusValues = suggestedStatuses,
        )
    }

    private class Prepared(
        val table: ParsedTable,
        val mapping: ValidatedMapping,
        val fileHash: String,
        val separator: Char,
        val encoding: MemberImportEncoding,
    )

    private fun prepare(
        bytes: ByteArray,
        dto: MemberImportMappingDto,
    ): Prepared {
        val decoded = decodeImportFile(bytes = bytes, requested = dto.encoding)
        val separator = parseSeparator(dto.separator)
        val table = parseImportTable(text = decoded.text, separator = separator)
        return Prepared(
            table = table,
            mapping = validateMapping(dto = dto, table = table),
            fileHash = sha256Hex(bytes),
            separator = separator,
            encoding = decoded.encoding,
        )
    }

    /** Must run inside a transaction: the context is the current database state. */
    private fun plan(prepared: Prepared): MemberImportPlan =
        planImport(
            table = prepared.table,
            mapping = prepared.mapping,
            ctx = loadImportContext(),
            fileHash = prepared.fileHash,
            separator = prepared.separator,
            encoding = prepared.encoding,
        )

    fun check(
        bytes: ByteArray,
        dto: MemberImportMappingDto,
        database: Database? = null,
    ): MemberImportCheckDto {
        val prepared = prepare(bytes = bytes, dto = dto)
        val plan =
            transaction(database) {
                plan(prepared)
            }
        return MemberImportCheckDto(
            rows = plan.rows.map { it.toDto() },
            createCount = plan.creates.size,
            skipCount = plan.skippedCount,
            createdByStatus = plan.createdByStatus(),
            withoutChapterCount = plan.withoutChapterCount(),
            canSignInLaterCount = plan.creates.count { MemberImportHint.CAN_SIGN_IN_LATER in it.hints },
            chaptersExist = plan.chaptersExist,
            planToken = plan.planToken,
        )
    }

    /**
     * One transaction: lock the organization settings row (serialises against a second apply and the CLI), plan again, compare the token,
     * insert, and write the audit entry last. A failed insert rolls everything back and throws the value-free [MemberImportWriteException].
     */
    fun apply(
        bytes: ByteArray,
        dto: MemberImportMappingDto,
        expectedPlanToken: String,
        actor: CurrentMember,
        database: Database? = null,
    ): ImportApplyOutcome {
        val prepared = prepare(bytes = bytes, dto = dto)
        return transaction(database) {
            val settings = OrganizationSettingsTable.selectAll().forUpdate().single()
            val plan = plan(prepared)
            if (plan.planToken != expectedPlanToken) return@transaction ImportApplyOutcome.PlanChanged
            val creates = plan.creates
            if (creates.isEmpty()) return@transaction ImportApplyOutcome.NothingToImport
            val storedZone = settings[OrganizationSettingsTable.timezone]
            val importZone =
                TimeZone.of(if (OrganizationTimeZoneRules.isValid(storedZone)) storedZone else OrganizationTimeZoneRules.DEFAULT_ZONE_ID)
            val now = DbClock.nowLocalDateTime()
            for (row in creates) {
                try {
                    insertImportedMember(prepared = row.prepared, chapterId = row.chapterId, importZone = importZone, now = now)
                } catch (e: Exception) {
                    // No cause: the underlying message would carry the row's values.
                    throw MemberImportWriteException(recordNumber = row.recordNumber)
                }
            }
            val byStatus = plan.createdByStatus()
            val mappedFields: List<MemberImportField> =
                prepared.mapping.columns.keys
                    .sorted()
            AuditLogRecorder.record(
                actorMemberId = actor.memberId,
                actorRole = actor.role,
                entityType = AuditEntityType.MEMBER_IMPORT,
                entityId = Uuid.random(),
                action = AuditAction.CREATE,
                after =
                    buildJsonObject {
                        put("created", creates.size)
                        put("skipped", plan.skippedCount)
                        putJsonObject("byStatus") { byStatus.forEach { (status, count) -> put(status.name, count) } }
                        put("withoutChapter", plan.withoutChapterCount())
                        put("encoding", prepared.encoding.name)
                        putJsonArray("mappedFields") { mappedFields.forEach { add(it.name) } }
                    }.toString(),
            )
            ImportApplyOutcome.Done(
                MemberImportApplyResultDto(
                    createdCount = creates.size,
                    skippedCount = plan.skippedCount,
                    createdByStatus = byStatus,
                    withoutChapterCount = plan.withoutChapterCount(),
                ),
            )
        }
    }

    private fun PlannedRow.toDto(): MemberImportRowResultDto =
        when (this) {
            is PlannedRow.Create ->
                MemberImportRowResultDto(
                    recordNumber = recordNumber,
                    create = true,
                    displayName = displayName,
                    email = email,
                    status = prepared.status,
                    hints = hints,
                )
            is PlannedRow.Skip ->
                MemberImportRowResultDto(
                    recordNumber = recordNumber,
                    create = false,
                    displayName = displayName,
                    email = email,
                    error = reason,
                    column = column,
                )
        }
}
