package network.lapis.cloud.server.rpc

import io.ktor.server.application.ApplicationCall
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.accounting.audit.CashAuditAccess
import network.lapis.cloud.server.accounting.audit.CashAuditChainProgress
import network.lapis.cloud.server.accounting.audit.CashAuditGrantStore
import network.lapis.cloud.server.accounting.audit.CashAuditGrantTable
import network.lapis.cloud.server.accounting.audit.CashAuditQueries
import network.lapis.cloud.server.accounting.audit.CashAuditScope
import network.lapis.cloud.server.accounting.audit.requireActiveCashAuditGrant
import network.lapis.cloud.server.audit.AuditChainVerifier
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.forMemberUpdate
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.RegionalChapterTreasurerTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.security.AccountRights
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.requireRole
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CashAuditAccountDto
import network.lapis.cloud.shared.domain.CashAuditBankLinePageDto
import network.lapis.cloud.shared.domain.CashAuditChainCheckSnapshot
import network.lapis.cloud.shared.domain.CashAuditChainOutcome
import network.lapis.cloud.shared.domain.CashAuditChainWindowDto
import network.lapis.cloud.shared.domain.CashAuditCostCenterDto
import network.lapis.cloud.shared.domain.CashAuditGrantAuditSnapshot
import network.lapis.cloud.shared.domain.CashAuditGrantDto
import network.lapis.cloud.shared.domain.CashAuditGrantInput
import network.lapis.cloud.shared.domain.CashAuditGrantStatus
import network.lapis.cloud.shared.domain.CashAuditJournalEntryDto
import network.lapis.cloud.shared.domain.CashAuditJournalPageDto
import network.lapis.cloud.shared.domain.CashAuditJournalQuery
import network.lapis.cloud.shared.domain.CashAuditLogEntryDto
import network.lapis.cloud.shared.domain.CashAuditLogQuery
import network.lapis.cloud.shared.domain.CashAuditOpenItemPageDto
import network.lapis.cloud.shared.domain.CashAuditPageQuery
import network.lapis.cloud.shared.domain.CashAuditRevokeInput
import network.lapis.cloud.shared.domain.CashAuditRules
import network.lapis.cloud.shared.domain.CashAuditSignOffInput
import network.lapis.cloud.shared.domain.CashAuditVerdict
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MyCashAuditGrantDto
import network.lapis.cloud.shared.rpc.CashAuditGrantChangedException
import network.lapis.cloud.shared.rpc.CashAuditGrantExistsException
import network.lapis.cloud.shared.rpc.CashAuditTargetNotEligibleException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.FormRefusalCode
import network.lapis.cloud.shared.rpc.FormRefusalException
import network.lapis.cloud.shared.rpc.FormRefusalField
import network.lapis.cloud.shared.rpc.ICashAuditService
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.RateLimitedException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.min
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection
import kotlin.uuid.Uuid

private val GRANT_ADMIN_ROLES = arrayOf(AccountRole.BOARD, AccountRole.ADMIN)
private val GRANT_READ_ROLES = arrayOf(AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN)

/** Default number of entries rehashed per call of the chain check. */
private const val CHAIN_WINDOW = 10_000L
private const val CHUNK = 1_000

/** How far back a fiscal year can be audited when the books are younger. */
private const val MIN_AUDITABLE_YEARS = 10

/** The audit log entry types an auditor may see: finance only, never member administration. */
private val CASH_AUDIT_VISIBLE_ENTITY_TYPES =
    listOf(
        AuditEntityType.JOURNAL_ENTRY,
        AuditEntityType.BANK_STATEMENT_IMPORT,
        AuditEntityType.BANK_ACCOUNT,
        AuditEntityType.OPEN_ITEM,
        AuditEntityType.OPEN_ITEM_NETTING,
        AuditEntityType.RECEIVABLE_DUNNING_NOTICE,
        AuditEntityType.PAYMENT_TRANSACTION,
        AuditEntityType.SEPA_DEBIT_BATCH,
        AuditEntityType.ACCOUNTING_EXPORT_RUN,
        AuditEntityType.FISCAL_YEAR_CLOSE,
        AuditEntityType.JOURNAL_POSTING_REJECTION,
        AuditEntityType.DONATION_RECEIPT,
        AuditEntityType.COLLECTIVE_RECEIPT_RUN,
    )

/**
 * V1.9.400 (audit F07) -- see [ICashAuditService]. The board manages grants (role gate); every auditor method starts with
 * `requireActiveCashAuditGrant` in the SAME transaction as its query. The only auditor write is the sign-off.
 */
internal class CashAuditService(
    private val call: ApplicationCall,
    private val rateLimiter: FederationInboxRateLimiter,
    private val readRateLimiter: FederationInboxRateLimiter,
    private val chainRateLimiter: FederationInboxRateLimiter,
    private val chainProgress: CashAuditChainProgress,
    /** Entries rehashed per call of the chain check; smaller only in tests. */
    private val chainWindow: Long = CHAIN_WINDOW,
) : ICashAuditService {
    override suspend fun listCashAuditGrants(): List<CashAuditGrantDto> {
        val current = resolveCurrentMember(call)
        current.requireRole(*GRANT_READ_ROLES)
        return transaction { toDtos(CashAuditGrantStore.all()) }
    }

    override suspend fun grantCashAudit(input: CashAuditGrantInput): CashAuditGrantDto {
        val current = administrator()
        val memberId = parse(raw = input.memberId, kind = "Member")
        return transaction {
            // The row lock serialises "one valid grant per member and year".
            val member =
                MemberTable
                    .selectAll()
                    .where { MemberTable.id eq memberId }
                    .forMemberUpdate()
                    .singleOrNull() ?: throw NotFoundException("Member not found")
            requireEligibleTarget(member = member, memberId = memberId)
            val today = OrganizationTimeZone.today()
            requireAuditableYear(year = input.fiscalYear, currentYear = today.year)
            requireValidUntil(validUntil = input.validUntil, today = today)
            val valid =
                CashAuditGrantStore
                    .ofMemberAndYear(memberId = memberId, fiscalYear = input.fiscalYear)
                    .any { it[CashAuditGrantTable.revokedAt] == null && it[CashAuditGrantTable.validUntil] >= today }
            if (valid) throw CashAuditGrantExistsException()
            val id =
                CashAuditGrantStore.insertGrantLocked(
                    memberId = memberId,
                    fiscalYear = input.fiscalYear,
                    validFrom = today,
                    validUntil = input.validUntil,
                    grantedBy = current.memberId,
                    now = DbClock.nowLocalDateTime(),
                )
            val row = requireNotNull(CashAuditGrantStore.byId(id))
            recordGrant(row = row, actor = current, action = AuditAction.CREATE, event = "GRANTED")
            toDtos(listOf(row)).single()
        }
    }

    override suspend fun revokeCashAudit(input: CashAuditRevokeInput): CashAuditGrantDto {
        val current = administrator()
        val grantId = parse(raw = input.grantId, kind = "CashAuditGrant")
        val reason = input.reason.trim()
        if (reason.isEmpty() || reason.length > CashAuditRules.REASON_MAX_LENGTH) {
            throw ConflictException("A reason of 1 to ${CashAuditRules.REASON_MAX_LENGTH} characters is required")
        }
        return transaction {
            CashAuditGrantStore.byId(grantId) ?: throw NotFoundException("Cash audit grant not found")
            val revoked =
                CashAuditGrantStore.revokeLocked(
                    grantId = grantId,
                    expectedVersion = input.version,
                    revokedBy = current.memberId,
                    reason = reason,
                    now = DbClock.nowLocalDateTime(),
                )
            if (!revoked) throw CashAuditGrantChangedException()
            val row = requireNotNull(CashAuditGrantStore.byId(grantId))
            recordGrant(row = row, actor = current, action = AuditAction.VOID, event = "REVOKED")
            toDtos(listOf(row)).single()
        }
    }

    override suspend fun suggestCashAuditValidUntil(fiscalYear: Int): LocalDate {
        val current = resolveCurrentMember(call)
        current.requireRole(*GRANT_ADMIN_ROLES)
        return transaction { CashAuditRules.suggestedValidUntil(fiscalYear = fiscalYear, today = OrganizationTimeZone.today()) }
    }

    override suspend fun listMyCashAuditGrants(): List<MyCashAuditGrantDto> {
        val current = resolveCurrentMember(call)
        return transaction { CashAuditGrantStore.ofMember(current.memberId).map { toMyDto(it) } }
    }

    override suspend fun auditJournalPage(
        grantId: String,
        query: CashAuditJournalQuery,
    ): CashAuditJournalPageDto {
        val current = auditReader()
        val id = parse(raw = grantId, kind = "CashAuditGrant")
        val afterId = query.afterId?.let { parse(raw = it, kind = "JournalEntry") }
        return transaction {
            val scope = current.requireActiveCashAuditGrant(id)
            CashAuditQueries.journalPage(scope = scope, afterDate = query.afterDate, afterId = afterId, limit = query.limit)
        }
    }

    override suspend fun auditJournalEntry(
        grantId: String,
        entryId: String,
    ): CashAuditJournalEntryDto {
        val current = auditReader()
        val id = parse(raw = grantId, kind = "CashAuditGrant")
        val entry = parse(raw = entryId, kind = "JournalEntry")
        return transaction {
            val scope = current.requireActiveCashAuditGrant(id)
            CashAuditQueries.journalEntry(scope = scope, entryId = entry) ?: throw NotFoundException("JournalEntry not found")
        }
    }

    override suspend fun auditAccounts(grantId: String): List<CashAuditAccountDto> {
        val current = auditReader()
        val id = parse(raw = grantId, kind = "CashAuditGrant")
        return transaction {
            val scope = current.requireActiveCashAuditGrant(id)
            CashAuditQueries.accounts(scope)
        }
    }

    override suspend fun auditCostCenters(grantId: String): List<CashAuditCostCenterDto> {
        val current = auditReader()
        val id = parse(raw = grantId, kind = "CashAuditGrant")
        return transaction {
            val scope = current.requireActiveCashAuditGrant(id)
            CashAuditQueries.costCenters(scope)
        }
    }

    override suspend fun auditBankLines(
        grantId: String,
        query: CashAuditPageQuery,
    ): CashAuditBankLinePageDto {
        val current = auditReader()
        val id = parse(raw = grantId, kind = "CashAuditGrant")
        val afterId = query.afterId?.let { parse(raw = it, kind = "BankStatementLine") }
        return transaction {
            val scope = current.requireActiveCashAuditGrant(id)
            CashAuditQueries.bankLines(scope = scope, afterDate = query.afterDate, afterId = afterId, limit = query.limit)
        }
    }

    override suspend fun auditOpenItems(
        grantId: String,
        query: CashAuditPageQuery,
    ): CashAuditOpenItemPageDto {
        val current = auditReader()
        val id = parse(raw = grantId, kind = "CashAuditGrant")
        val afterId = query.afterId?.let { parse(raw = it, kind = "OpenItem") }
        return transaction {
            val scope = current.requireActiveCashAuditGrant(id)
            CashAuditQueries.openItems(scope = scope, afterDate = query.afterDate, afterId = afterId, limit = query.limit)
        }
    }

    override suspend fun auditLog(
        grantId: String,
        query: CashAuditLogQuery,
    ): List<CashAuditLogEntryDto> {
        val current = auditReader()
        val id = parse(raw = grantId, kind = "CashAuditGrant")
        return transaction {
            val scope = current.requireActiveCashAuditGrant(id)
            val (from, to) = yearBounds(scope)
            var condition =
                (AuditLogEntryTable.entityType inList CASH_AUDIT_VISIBLE_ENTITY_TYPES) and
                    (AuditLogEntryTable.occurredAt greaterEq from) and (AuditLogEntryTable.occurredAt less to)
            query.beforeSequenceNumber?.let { condition = condition and (AuditLogEntryTable.sequenceNumber less it) }
            val rows =
                AuditLogEntryTable
                    .selectAll()
                    .where { condition }
                    .orderBy(AuditLogEntryTable.sequenceNumber to SortOrder.DESC)
                    .limit(CashAuditQueries.pageSize(query.limit))
                    .toList()
            val journalIds =
                rows
                    .filter { it[AuditLogEntryTable.entityType] == AuditEntityType.JOURNAL_ENTRY }
                    .map { it[AuditLogEntryTable.entityId] }
            val vouchers =
                journalIds
                    .distinct()
                    .chunked(CHUNK)
                    .flatMap { chunk ->
                        JournalEntryTable
                            .select(JournalEntryTable.id, JournalEntryTable.voucherReference)
                            .where { JournalEntryTable.id inList chunk }
                            .mapNotNull { row -> row[JournalEntryTable.voucherReference]?.let { row[JournalEntryTable.id] to it } }
                    }.toMap()
            rows.map { row ->
                CashAuditLogEntryDto(
                    sequenceNumber = row[AuditLogEntryTable.sequenceNumber],
                    occurredAt = row[AuditLogEntryTable.occurredAt],
                    entityType = row[AuditLogEntryTable.entityType],
                    action = row[AuditLogEntryTable.action],
                    reference = vouchers[row[AuditLogEntryTable.entityId]] ?: row[AuditLogEntryTable.entityId].toString(),
                )
            }
        }
    }

    override suspend fun verifyCashAuditChainWindow(
        grantId: String,
        cursor: Long?,
    ): CashAuditChainWindowDto {
        val current = resolveCurrentMember(call)
        val id = parse(raw = grantId, kind = "CashAuditGrant")
        if (!chainRateLimiter.checkAndRecord("cash-audit-chain:${current.memberId}")) throw RateLimitedException()
        // One snapshot per window; the result is recorded in a second transaction (the chain lock must not be taken on an old snapshot).
        val window =
            transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) {
                val scope = current.requireActiveCashAuditGrant(id)
                checkWindow(scope = scope, cursor = cursor?.takeIf { chainProgress.matches(grantId = id, cursor = it) })
            }
        if (window.outcome == CashAuditChainOutcome.IN_PROGRESS) {
            chainProgress.remember(grantId = id, cursor = requireNotNull(window.nextCursor))
        } else {
            chainProgress.forget(id)
            transaction {
                val scope = current.requireActiveCashAuditGrant(id)
                AuditLogRecorder.record(
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                    entityType = AuditEntityType.CASH_AUDIT_CHAIN_CHECK,
                    entityId = id,
                    action = AuditAction.CREATE,
                    before = null,
                    after =
                        Json.encodeToString(
                            CashAuditChainCheckSnapshot.serializer(),
                            CashAuditChainCheckSnapshot(
                                fiscalYear = scope.fiscalYear,
                                checked = window.checked,
                                total = window.total,
                                outcome = window.outcome.name,
                                brokenAtSequenceNumber = window.brokenAt,
                            ),
                        ),
                )
            }
        }
        // Neither the sequence number of a break nor any content goes back to the auditor.
        return CashAuditChainWindowDto(
            checked = window.checked,
            total = window.total,
            nextCursor = window.nextCursor,
            outcome = window.outcome,
        )
    }

    private data class Window(
        val checked: Int,
        val total: Int,
        val nextCursor: Long?,
        val outcome: CashAuditChainOutcome,
        val brokenAt: Long? = null,
    )

    /**
     * The year's share of the GLOBAL sequence, without any filter (a filtered chain would look broken). [cursor] is the last sequence number
     * already verified.
     */
    private fun checkWindow(
        scope: CashAuditScope,
        cursor: Long?,
    ): Window {
        val (from, to) = yearBounds(scope)
        val lowest = AuditLogEntryTable.sequenceNumber.min()
        val highest = AuditLogEntryTable.sequenceNumber.max()
        val bounds =
            AuditLogEntryTable
                .select(lowest, highest)
                .where { (AuditLogEntryTable.occurredAt greaterEq from) and (AuditLogEntryTable.occurredAt less to) }
                .single()
        val first = bounds[lowest]
        val last = bounds[highest]
        if (first == null || last == null) return Window(checked = 0, total = 0, nextCursor = null, outcome = CashAuditChainOutcome.OK)
        val start = cursor?.let { it + 1 }?.coerceIn(first, last) ?: first
        val end = minOf(start + chainWindow - 1, last)
        val rows =
            AuditLogEntryTable
                .selectAll()
                .where { (AuditLogEntryTable.sequenceNumber greaterEq start) and (AuditLogEntryTable.sequenceNumber lessEq end) }
                .orderBy(AuditLogEntryTable.sequenceNumber to SortOrder.ASC)
                .toList()
        val result = AuditChainVerifier.verify(rows)
        val total = (last - first + 1).toInt()
        val checked = (end - first + 1).toInt()
        return when {
            !result.valid ->
                Window(
                    checked = checked,
                    total = total,
                    nextCursor = null,
                    outcome = CashAuditChainOutcome.BROKEN,
                    brokenAt = result.brokenAtSequenceNumber,
                )
            end >= last -> Window(checked = total, total = total, nextCursor = null, outcome = CashAuditChainOutcome.OK)
            else -> Window(checked = checked, total = total, nextCursor = end, outcome = CashAuditChainOutcome.IN_PROGRESS)
        }
    }

    override suspend fun submitCashAuditSignOff(input: CashAuditSignOffInput): MyCashAuditGrantDto {
        val current = resolveCurrentMember(call)
        val grantId = parse(raw = input.grantId, kind = "CashAuditGrant")
        val note = input.note.trim()
        if (note.isEmpty() || note.length > CashAuditRules.NOTE_MAX_LENGTH) {
            throw ConflictException("A note of 1 to ${CashAuditRules.NOTE_MAX_LENGTH} characters is required")
        }
        if (!rateLimiter.checkAndRecord("cash-audit:${current.memberId}")) throw RateLimitedException()
        return transaction {
            current.requireActiveCashAuditGrant(grantId)
            val signed =
                CashAuditGrantStore.signOffLocked(
                    grantId = grantId,
                    expectedVersion = input.version,
                    verdict = input.verdict,
                    note = note,
                    now = DbClock.nowLocalDateTime(),
                )
            if (!signed) throw CashAuditGrantChangedException()
            val row = requireNotNull(CashAuditGrantStore.byId(grantId))
            recordGrant(row = row, actor = current, action = AuditAction.POST, event = "SIGNED_OFF")
            toMyDto(row)
        }
    }

    /** Every auditor read is throttled per member, before any database work of the read itself. */
    private fun auditReader(): CurrentMember {
        val current = resolveCurrentMember(call)
        if (!readRateLimiter.checkAndRecord("cash-audit-read:${current.memberId}")) throw RateLimitedException()
        return current
    }

    private fun administrator(): CurrentMember {
        val current = resolveCurrentMember(call)
        current.requireRole(*GRANT_ADMIN_ROLES)
        if (!rateLimiter.checkAndRecord("cash-audit:${current.memberId}")) throw RateLimitedException()
        return current
    }

    private fun requireEligibleTarget(
        member: ResultRow,
        memberId: Uuid,
    ) {
        if (member[MemberTable.status] != MemberStatus.ACTIVE) throw CashAuditTargetNotEligibleException(reason = "NOT_ACTIVE_MEMBER")
        val role =
            (MemberTable leftJoin AccountTable)
                .selectAll()
                .where { MemberTable.id eq memberId }
                .single()
                .let { AccountRights.effectiveRoleOrNull(it) }
        if (role != null && role != AccountRole.MEMBER) throw CashAuditTargetNotEligibleException(reason = "HAS_OFFICE")
        val chapterTreasurer =
            RegionalChapterTreasurerTable
                .selectAll()
                .where { (RegionalChapterTreasurerTable.memberId eq memberId) and RegionalChapterTreasurerTable.revokedAt.isNull() }
                .count() > 0
        if (chapterTreasurer) throw CashAuditTargetNotEligibleException(reason = "CHAPTER_TREASURER")
    }

    private fun requireAuditableYear(
        year: Int,
        currentYear: Int,
    ) {
        val earliestColumn = JournalEntryTable.entryDate.min()
        val earliest =
            JournalEntryTable
                .select(earliestColumn)
                .single()[earliestColumn]
                ?.year
        val lowest = minOf(earliest ?: currentYear, currentYear - MIN_AUDITABLE_YEARS)
        if (year < lowest || year > currentYear) throw NotFoundException("Fiscal year $year cannot be audited")
    }

    private fun requireValidUntil(
        validUntil: LocalDate,
        today: LocalDate,
    ) {
        val code =
            when {
                validUntil < today -> FormRefusalCode.END_BEFORE_START
                validUntil == today -> FormRefusalCode.START_IN_PAST
                validUntil > today.plus(DatePeriod(months = CashAuditRules.MAX_MONTHS)) -> FormRefusalCode.TOO_LONG
                else -> return
            }
        throw FormRefusalException(message = "Invalid end date", code = code.name, field = FormRefusalField.VALID_UNTIL.name)
    }

    private fun yearBounds(scope: CashAuditScope) =
        OrganizationTimeZone.systemStartOfDay(scope.from) to
            OrganizationTimeZone.systemStartOfDay(scope.through.plus(DatePeriod(days = 1)))

    private fun recordGrant(
        row: ResultRow,
        actor: CurrentMember,
        action: AuditAction,
        event: String,
    ) {
        AuditLogRecorder.record(
            actorMemberId = actor.memberId,
            actorRole = actor.role,
            entityType = AuditEntityType.CASH_AUDIT_GRANT,
            entityId = row[CashAuditGrantTable.id],
            action = action,
            before = null,
            after =
                Json.encodeToString(
                    CashAuditGrantAuditSnapshot.serializer(),
                    CashAuditGrantAuditSnapshot(
                        grantId = row[CashAuditGrantTable.id].toString(),
                        memberId = row[CashAuditGrantTable.memberId].toString(),
                        fiscalYear = row[CashAuditGrantTable.fiscalYear],
                        validFrom = row[CashAuditGrantTable.validFrom].toString(),
                        validUntil = row[CashAuditGrantTable.validUntil].toString(),
                        event = event,
                        verdict = row[CashAuditGrantTable.signOffVerdict],
                    ),
                ),
        )
    }

    private fun toDtos(rows: List<ResultRow>): List<CashAuditGrantDto> {
        val names =
            rows
                .map { it[CashAuditGrantTable.memberId] }
                .distinct()
                .chunked(CHUNK)
                .flatMap { chunk ->
                    MemberTable
                        .select(MemberTable.id, MemberTable.displayName)
                        .where { MemberTable.id inList chunk }
                        .map { it[MemberTable.id] to it[MemberTable.displayName] }
                }.toMap()
        val today = OrganizationTimeZone.today()
        return rows.map {
            CashAuditGrantDto(
                id = it[CashAuditGrantTable.id].toString(),
                memberId = it[CashAuditGrantTable.memberId].toString(),
                memberDisplayName = names[it[CashAuditGrantTable.memberId]].orEmpty(),
                fiscalYear = it[CashAuditGrantTable.fiscalYear],
                validFrom = it[CashAuditGrantTable.validFrom],
                validUntil = it[CashAuditGrantTable.validUntil],
                status = CashAuditAccess.statusOf(row = it, today = today),
                grantedAt = it[CashAuditGrantTable.grantedAt],
                revokedAt = it[CashAuditGrantTable.revokedAt],
                revokeReason = it[CashAuditGrantTable.revokeReason],
                signOffVerdict = it[CashAuditGrantTable.signOffVerdict]?.let(CashAuditVerdict::valueOf),
                signOffNote = it[CashAuditGrantTable.signOffNote],
                signedOffAt = it[CashAuditGrantTable.signedOffAt],
                version = it[CashAuditGrantTable.version],
            )
        }
    }

    private fun toMyDto(row: ResultRow): MyCashAuditGrantDto {
        val status: CashAuditGrantStatus = CashAuditAccess.statusOf(row = row, today = OrganizationTimeZone.today())
        return MyCashAuditGrantDto(
            id = row[CashAuditGrantTable.id].toString(),
            fiscalYear = row[CashAuditGrantTable.fiscalYear],
            validFrom = row[CashAuditGrantTable.validFrom],
            validUntil = row[CashAuditGrantTable.validUntil],
            status = status,
            version = row[CashAuditGrantTable.version],
            signOffVerdict = row[CashAuditGrantTable.signOffVerdict]?.let(CashAuditVerdict::valueOf),
            signOffNote = row[CashAuditGrantTable.signOffNote],
            signedOffAt = row[CashAuditGrantTable.signedOffAt],
        )
    }

    private fun parse(
        raw: String,
        kind: String,
    ): Uuid = runCatching { Uuid.parse(raw) }.getOrElse { throw NotFoundException("Invalid $kind id") }
}
