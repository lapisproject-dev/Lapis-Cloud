package network.lapis.cloud.server.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.ApplicationCall
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.accounting.fiscal.FiscalPeriodLock
import network.lapis.cloud.server.accounting.fiscal.FiscalYearCloseEventTable
import network.lapis.cloud.server.accounting.fiscal.FiscalYearCloseTable
import network.lapis.cloud.server.accounting.journal.JournalConsistency
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.forNonKeyUpdate
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.SessionStepUpGate
import network.lapis.cloud.server.security.StepUpGate
import network.lapis.cloud.server.security.requireRole
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.FiscalYearCloseAuditSnapshot
import network.lapis.cloud.shared.domain.FiscalYearCloseEvent
import network.lapis.cloud.shared.domain.FiscalYearClosePreviewDto
import network.lapis.cloud.shared.domain.FiscalYearHistoryDto
import network.lapis.cloud.shared.domain.FiscalYearHistoryEventDto
import network.lapis.cloud.shared.domain.FiscalYearOverviewDto
import network.lapis.cloud.shared.domain.FiscalYearRowDto
import network.lapis.cloud.shared.domain.FiscalYearState
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.StepUpPurpose
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.FiscalYearFourEyesException
import network.lapis.cloud.shared.rpc.FiscalYearNotClosableException
import network.lapis.cloud.shared.rpc.FiscalYearStateChangedException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.IFiscalYearCloseService
import network.lapis.cloud.shared.rpc.StepUpRequiredException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

private val CLOSE_ROLES = arrayOf(AccountRole.TREASURER, AccountRole.ADMIN)
private const val MIN_REASON = 10
private const val MAX_TEXT = 1000

/** Oldest year offered in the overview, counted back from the current one (bounds the response). */
private const val MAX_OVERVIEW_YEARS = 100

/** V1.9.404: most history entries of one year returned at once. */
private const val HISTORY_LIMIT = 200

private val logger = KotlinLogging.logger {}

private const val EVENT_REQUESTED = "REQUESTED"
private const val EVENT_WITHDRAWN = "WITHDRAWN"
private const val EVENT_REJECTED = "REJECTED"
private const val EVENT_CONFIRMED = "CONFIRMED"
private const val EVENT_REOPENED = "REOPENED"

/**
 * V1.9.399 (audit F06), see [IFiscalYearCloseService] and `docs/architecture/fiscal-year-close.adoc`.
 *
 * Every change locks the `organization_settings` row first (the row every booking holds `FOR SHARE`), then the year's row, and writes
 * the audit entry last. Each state change is guarded by the row's `version`.
 *
 * V1.9.404: reopening additionally needs a fresh step-up ([StepUpPurpose.FISCAL_YEAR_REOPEN], bound to the year). It is consumed only
 * after every other check passed, so a typo or a stale view does not burn it. Fail closed: if the write then fails anyway, the grant is
 * gone and the person enters the password again.
 */
class FiscalYearCloseService internal constructor(
    private val call: ApplicationCall,
    private val stepUpGate: StepUpGate,
) : IFiscalYearCloseService {
    constructor(call: ApplicationCall) : this(call = call, stepUpGate = SessionStepUpGate())

    override suspend fun getFiscalYearOverview(): FiscalYearOverviewDto {
        val current = requireCloser()
        return transaction {
            val lockedThrough = FiscalPeriodLock.lockedThroughForRead()
            val rows = FiscalYearCloseTable.selectAll().toList().associateBy { it[FiscalYearCloseTable.fiscalYear] }
            val lastEnded = OrganizationTimeZone.today().year - 1
            val first =
                listOfNotNull(earliestEntryYear(), rows.keys.minOrNull())
                    .minOrNull()
                    ?.coerceAtLeast(lastEnded - MAX_OVERVIEW_YEARS)
            val years = if (first == null || first > lastEnded) emptyList() else (first..lastEnded).toList()
            val names = displayNames(rows.values)
            val oldest = oldestOpenYear(lockedThrough)
            FiscalYearOverviewDto(
                lockedThrough = lockedThrough,
                years =
                    years.map {
                        rowDto(
                            year = it,
                            row = rows[it],
                            lockedThrough = lockedThrough,
                            oldest = oldest,
                            current = current,
                            names = names,
                        )
                    },
            )
        }
    }

    override suspend fun getFiscalYearClosePreview(year: Int): FiscalYearClosePreviewDto {
        requireCloser()
        requireYear(year)
        return transaction {
            val row = yearRow(year)
            val (posted, drafts) = counts(year)
            val requested = row?.takeIf { it[FiscalYearCloseTable.state] == FiscalYearState.CLOSE_REQUESTED.name }
            val requestedPosted = requested?.get(FiscalYearCloseTable.requestedPostedCount)
            val requestedDrafts = requested?.get(FiscalYearCloseTable.requestedDraftCount)
            FiscalYearClosePreviewDto(
                year = year,
                postedCount = posted,
                draftCount = drafts,
                unbalancedPostedCount =
                    JournalConsistency.countUnbalancedPostedEntries(from = firstDay(year), to = lastDay(year)).toInt(),
                requestedPostedCount = requestedPosted,
                requestedDraftCount = requestedDrafts,
                changedSinceRequest = requested != null && (requestedPosted != posted || requestedDrafts != drafts),
            )
        }
    }

    override suspend fun requestFiscalYearClose(
        year: Int,
        note: String?,
        expectedVersion: Int?,
    ): FiscalYearRowDto {
        val current = requireCloser()
        requireYear(year)
        val cleanNote = note?.trim()?.takeIf { it.isNotEmpty() }?.let { requireText(text = it, min = 1) }
        return try {
            transaction {
                val lockedThrough = lockSettings()
                requireClosable(year = year, lockedThrough = lockedThrough)
                val row = lockYearRow(year)
                val state = row?.let { FiscalYearState.valueOf(it[FiscalYearCloseTable.state]) } ?: FiscalYearState.OPEN
                if (row?.get(FiscalYearCloseTable.version) != expectedVersion ||
                    (state != FiscalYearState.OPEN && state != FiscalYearState.REOPENED)
                ) {
                    throw FiscalYearStateChangedException()
                }
                val (posted, drafts) = counts(year)
                val now = DbClock.nowLocalDateTime()
                val rowId: Uuid
                if (row == null) {
                    rowId = Uuid.random()
                    FiscalYearCloseTable.insert {
                        it[id] = rowId
                        it[fiscalYear] = year
                        it[FiscalYearCloseTable.state] = FiscalYearState.CLOSE_REQUESTED.name
                        it[requestedBy] = current.memberId
                        it[requestedAt] = now
                        it[requestNote] = cleanNote
                        it[requestedPostedCount] = posted
                        it[requestedDraftCount] = drafts
                        it[version] = 1
                    }
                } else {
                    rowId = row[FiscalYearCloseTable.id]
                    bump(row = row) {
                        it[FiscalYearCloseTable.state] = FiscalYearState.CLOSE_REQUESTED.name
                        it[requestedBy] = current.memberId
                        it[requestedAt] = now
                        it[requestNote] = cleanNote
                        it[requestedPostedCount] = posted
                        it[requestedDraftCount] = drafts
                        it[confirmedBy] = null
                        it[confirmedAt] = null
                    }
                }
                record(
                    current = current,
                    year = year,
                    event = EVENT_REQUESTED,
                    state = FiscalYearState.CLOSE_REQUESTED,
                    lockedThrough = lockedThrough,
                    rowId = rowId,
                    action = AuditAction.CREATE,
                    note = cleanNote,
                    posted = posted,
                    drafts = drafts,
                )
                loadRow(year = year, current = current)
            }
        } catch (e: ExposedSQLException) {
            // Two first requests for a year: UNIQUE(fiscal_year) lets one win.
            if (e.isUniqueViolation()) throw FiscalYearStateChangedException()
            throw e
        }
    }

    override suspend fun confirmFiscalYearClose(
        year: Int,
        expectedVersion: Int,
    ): FiscalYearRowDto {
        val current = requireCloser()
        requireYear(year)
        return transaction {
            val lockedThrough = lockSettings()
            val row = requireRequested(year = year, expectedVersion = expectedVersion)
            if (row[FiscalYearCloseTable.requestedBy] == current.memberId) throw FiscalYearFourEyesException()
            requireClosable(year = year, lockedThrough = lockedThrough)
            val (posted, drafts) = counts(year)
            val newLock = lastDay(year)
            bump(row = row) {
                it[FiscalYearCloseTable.state] = FiscalYearState.CLOSED.name
                it[confirmedBy] = current.memberId
                it[confirmedAt] = DbClock.nowLocalDateTime()
            }
            setLockedThrough(newLock)
            record(
                current = current,
                year = year,
                event = EVENT_CONFIRMED,
                state = FiscalYearState.CLOSED,
                lockedThrough = newLock,
                rowId = row[FiscalYearCloseTable.id],
                posted = posted,
                drafts = drafts,
            )
            loadRow(year = year, current = current)
        }
    }

    override suspend fun rejectFiscalYearClose(
        year: Int,
        reason: String,
        expectedVersion: Int,
    ): FiscalYearRowDto {
        val current = requireCloser()
        requireYear(year)
        val cleanReason = requireText(text = reason.trim(), min = MIN_REASON)
        return transaction {
            val lockedThrough = lockSettings()
            val row = requireRequested(year = year, expectedVersion = expectedVersion)
            if (row[FiscalYearCloseTable.requestedBy] == current.memberId) throw FiscalYearFourEyesException()
            bump(row = row) { it[FiscalYearCloseTable.state] = FiscalYearState.OPEN.name }
            record(
                current = current,
                year = year,
                event = EVENT_REJECTED,
                state = FiscalYearState.OPEN,
                lockedThrough = lockedThrough,
                rowId = row[FiscalYearCloseTable.id],
                note = cleanReason,
            )
            loadRow(year = year, current = current)
        }
    }

    override suspend fun withdrawFiscalYearClose(
        year: Int,
        expectedVersion: Int,
    ): FiscalYearRowDto {
        val current = requireCloser()
        requireYear(year)
        return transaction {
            val lockedThrough = lockSettings()
            val row = requireRequested(year = year, expectedVersion = expectedVersion)
            if (row[FiscalYearCloseTable.requestedBy] != current.memberId && current.role != AccountRole.ADMIN) {
                throw ForbiddenException()
            }
            bump(row = row) { it[FiscalYearCloseTable.state] = FiscalYearState.OPEN.name }
            record(
                current = current,
                year = year,
                event = EVENT_WITHDRAWN,
                state = FiscalYearState.OPEN,
                lockedThrough = lockedThrough,
                rowId = row[FiscalYearCloseTable.id],
            )
            loadRow(year = year, current = current)
        }
    }

    override suspend fun reopenFiscalYear(
        year: Int,
        reason: String,
        typedYear: Int,
        expectedVersion: Int,
    ): FiscalYearRowDto {
        val current = resolveCurrentMember(call)
        current.requireRole(AccountRole.ADMIN)
        requireYear(year)
        if (typedYear != year) throw BadRequestException("The typed year does not match")
        val cleanReason = requireText(text = reason.trim(), min = MIN_REASON)
        // Read-only precheck so that nothing that would be refused anyway consumes the step-up; the write below repeats it under the locks.
        transaction {
            requireReopenable(
                row = yearRow(year),
                expectedVersion = expectedVersion,
                year = year,
                lockedThrough = FiscalPeriodLock.lockedThroughForRead(),
            )
        }
        requireStepUp(current = current, purpose = StepUpPurpose.FISCAL_YEAR_REOPEN, subject = year.toString())
        return transaction {
            val lockedThrough = lockSettings()
            val row =
                requireReopenable(row = lockYearRow(year), expectedVersion = expectedVersion, year = year, lockedThrough = lockedThrough)
            val previousClosed = yearRow(year - 1)?.get(FiscalYearCloseTable.state) == FiscalYearState.CLOSED.name
            val newLock = if (previousClosed) lastDay(year - 1) else null
            bump(row = row) {
                it[FiscalYearCloseTable.state] = FiscalYearState.REOPENED.name
                it[reopenedBy] = current.memberId
                it[reopenedAt] = DbClock.nowLocalDateTime()
                it[reopenReason] = cleanReason
            }
            setLockedThrough(newLock)
            record(
                current = current,
                year = year,
                event = EVENT_REOPENED,
                state = FiscalYearState.REOPENED,
                lockedThrough = newLock,
                rowId = row[FiscalYearCloseTable.id],
                note = cleanReason,
            )
            loadRow(year = year, current = current)
        }
    }

    private fun requireReopenable(
        row: ResultRow?,
        expectedVersion: Int,
        year: Int,
        lockedThrough: LocalDate?,
    ): ResultRow {
        if (row == null ||
            row[FiscalYearCloseTable.version] != expectedVersion ||
            row[FiscalYearCloseTable.state] != FiscalYearState.CLOSED.name
        ) {
            throw FiscalYearStateChangedException()
        }
        // Gapless: only the latest closed year can be opened again.
        if (lockedThrough?.year != year) throw FiscalYearNotClosableException(reason = "NOT_LATEST_CLOSED")
        return row
    }

    private fun requireStepUp(
        current: CurrentMember,
        purpose: StepUpPurpose,
        subject: String?,
    ) {
        if (!stepUpGate.consume(call = call, memberId = current.memberId, purpose = purpose, subject = subject)) {
            throw StepUpRequiredException(purpose = purpose.name)
        }
    }

    override suspend fun getFiscalYearHistory(year: Int): FiscalYearHistoryDto {
        requireCloser()
        requireYear(year)
        return transaction {
            val rows =
                FiscalYearCloseEventTable
                    .selectAll()
                    .where { FiscalYearCloseEventTable.fiscalYear eq year }
                    .orderBy(FiscalYearCloseEventTable.occurredAt to SortOrder.DESC, FiscalYearCloseEventTable.id to SortOrder.DESC)
                    .limit(HISTORY_LIMIT + 1)
                    .toList()
            val names = namesById(rows.mapNotNull { it[FiscalYearCloseEventTable.actorMemberId] }.distinct())
            FiscalYearHistoryDto(
                year = year,
                events = rows.take(HISTORY_LIMIT).mapNotNull { historyEvent(row = it, names = names) },
                truncated = rows.size > HISTORY_LIMIT,
            )
        }
    }

    private fun historyEvent(
        row: ResultRow,
        names: Map<Uuid, String>,
    ): FiscalYearHistoryEventDto? {
        val event = FiscalYearCloseEvent.entries.firstOrNull { it.name == row[FiscalYearCloseEventTable.event] }
        if (event == null) {
            logger.warn { "Skipping a fiscal year history entry with an unknown event" }
            return null
        }
        return FiscalYearHistoryEventDto(
            event = event,
            actorDisplayName = row[FiscalYearCloseEventTable.actorMemberId]?.let { names[it] },
            actorRole = AccountRole.entries.firstOrNull { it.name == row[FiscalYearCloseEventTable.actorRole] },
            occurredAt = row[FiscalYearCloseEventTable.occurredAt],
            note = row[FiscalYearCloseEventTable.note],
            postedCount = row[FiscalYearCloseEventTable.postedCount],
            draftCount = row[FiscalYearCloseEventTable.draftCount],
        )
    }

    private suspend fun requireCloser(): CurrentMember {
        val current = resolveCurrentMember(call)
        current.requireRole(*CLOSE_ROLES)
        return current
    }

    private fun requireYear(year: Int) {
        if (year !in 1900..9999) throw BadRequestException("fiscal year out of range")
    }

    private fun requireText(
        text: String,
        min: Int,
    ): String {
        if (text.length < min || text.length > MAX_TEXT || text.any { it.isISOControl() && it != '\n' }) {
            throw BadRequestException("The text must have $min to $MAX_TEXT characters without control characters")
        }
        return text
    }

    /** Takes the lock that conflicts with the `FOR SHARE` of every booking and returns the current lock date. */
    private fun lockSettings(): LocalDate? =
        OrganizationSettingsTable
            .selectAll()
            .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
            .forNonKeyUpdate()
            .singleOrNull()
            ?.get(OrganizationSettingsTable.fiscalLockedThrough)

    private fun setLockedThrough(date: LocalDate?) {
        OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
            it[fiscalLockedThrough] = date
        }
    }

    private fun yearRow(year: Int): ResultRow? =
        FiscalYearCloseTable.selectAll().where { FiscalYearCloseTable.fiscalYear eq year }.singleOrNull()

    private fun lockYearRow(year: Int): ResultRow? =
        FiscalYearCloseTable
            .selectAll()
            .where { FiscalYearCloseTable.fiscalYear eq year }
            .forNonKeyUpdate()
            .singleOrNull()

    private fun requireRequested(
        year: Int,
        expectedVersion: Int,
    ): ResultRow {
        val row = lockYearRow(year) ?: throw FiscalYearStateChangedException()
        if (row[FiscalYearCloseTable.version] != expectedVersion ||
            row[FiscalYearCloseTable.state] != FiscalYearState.CLOSE_REQUESTED.name
        ) {
            throw FiscalYearStateChangedException()
        }
        return row
    }

    private fun bump(
        row: ResultRow,
        change: FiscalYearCloseTable.(org.jetbrains.exposed.v1.core.statements.UpdateStatement) -> Unit,
    ) {
        val expected = row[FiscalYearCloseTable.version]
        val updated =
            FiscalYearCloseTable.update({
                (FiscalYearCloseTable.id eq row[FiscalYearCloseTable.id]) and (FiscalYearCloseTable.version eq expected)
            }) {
                change(it)
                it[version] = expected + 1
            }
        if (updated != 1) throw FiscalYearStateChangedException()
    }

    /** The year that may be closed next: the one after the lock, or the year of the oldest booking while nothing is closed. */
    private fun oldestOpenYear(lockedThrough: LocalDate?): Int? = if (lockedThrough != null) lockedThrough.year + 1 else earliestEntryYear()

    private fun earliestEntryYear(): Int? =
        JournalEntryTable
            .select(JournalEntryTable.entryDate)
            .orderBy(JournalEntryTable.entryDate, SortOrder.ASC)
            .limit(1)
            .firstOrNull()
            ?.get(JournalEntryTable.entryDate)
            ?.year

    private fun requireClosable(
        year: Int,
        lockedThrough: LocalDate?,
    ) {
        if (year >= OrganizationTimeZone.today().year) throw FiscalYearNotClosableException(reason = "YEAR_NOT_ENDED")
        val oldest = oldestOpenYear(lockedThrough) ?: throw FiscalYearNotClosableException(reason = "NOTHING_TO_CLOSE")
        if (year != oldest) throw FiscalYearNotClosableException(reason = "NOT_OLDEST_OPEN")
    }

    /** POSTED and DRAFT entries dated in [year]. */
    private fun counts(year: Int): Pair<Int, Int> {
        fun count(status: JournalEntryStatus) =
            JournalEntryTable
                .selectAll()
                .where {
                    (JournalEntryTable.status eq status) and
                        (JournalEntryTable.entryDate greaterEq firstDay(year)) and
                        (JournalEntryTable.entryDate lessEq lastDay(year))
                }.count()
                .toInt()
        return count(JournalEntryStatus.POSTED) to count(JournalEntryStatus.DRAFT)
    }

    private fun record(
        current: CurrentMember,
        year: Int,
        event: String,
        state: FiscalYearState,
        lockedThrough: LocalDate?,
        rowId: Uuid,
        action: AuditAction = AuditAction.UPDATE,
        note: String? = null,
        posted: Int? = null,
        drafts: Int? = null,
    ) {
        FiscalYearCloseEventTable.insert {
            it[id] = Uuid.random()
            it[fiscalYear] = year
            it[FiscalYearCloseEventTable.event] = event
            it[actorMemberId] = current.memberId
            it[actorRole] = current.role.name
            it[occurredAt] = DbClock.nowLocalDateTime()
            it[FiscalYearCloseEventTable.note] = note
            it[postedCount] = posted
            it[draftCount] = drafts
        }
        AuditLogRecorder.record(
            actorMemberId = current.memberId,
            actorRole = current.role,
            entityType = AuditEntityType.FISCAL_YEAR_CLOSE,
            entityId = rowId,
            action = action,
            before = null,
            after =
                Json.encodeToString(
                    FiscalYearCloseAuditSnapshot.serializer(),
                    FiscalYearCloseAuditSnapshot(
                        fiscalYear = year,
                        event = event,
                        state = state.name,
                        lockedThrough = lockedThrough?.toString(),
                        postedCount = posted,
                        draftCount = drafts,
                        note = note,
                    ),
                ),
        )
    }

    private fun displayNames(rows: Collection<ResultRow>): Map<Uuid, String> {
        val ids =
            rows
                .flatMap {
                    listOfNotNull(
                        it[FiscalYearCloseTable.requestedBy],
                        it[FiscalYearCloseTable.confirmedBy],
                        it[FiscalYearCloseTable.reopenedBy],
                    )
                }.distinct()
        return namesById(ids)
    }

    private fun namesById(ids: List<Uuid>): Map<Uuid, String> {
        if (ids.isEmpty()) return emptyMap()
        return MemberTable
            .select(MemberTable.id, MemberTable.displayName)
            .where { MemberTable.id inList ids }
            .associate { it[MemberTable.id] to it[MemberTable.displayName] }
    }

    private fun loadRow(
        year: Int,
        current: CurrentMember,
    ): FiscalYearRowDto {
        val lockedThrough = FiscalPeriodLock.lockedThroughForRead()
        val row = yearRow(year)
        return rowDto(
            year = year,
            row = row,
            lockedThrough = lockedThrough,
            oldest = oldestOpenYear(lockedThrough),
            current = current,
            names = displayNames(listOfNotNull(row)),
        )
    }

    private fun rowDto(
        year: Int,
        row: ResultRow?,
        lockedThrough: LocalDate?,
        oldest: Int?,
        current: CurrentMember,
        names: Map<Uuid, String>,
    ): FiscalYearRowDto {
        val stored = row?.let { FiscalYearState.valueOf(it[FiscalYearCloseTable.state]) } ?: FiscalYearState.OPEN
        val state = if (row == null && lockedThrough != null && year <= lockedThrough.year) FiscalYearState.CLOSED else stored
        val (posted, drafts) = counts(year)
        val requested = state == FiscalYearState.CLOSE_REQUESTED
        val ownRequest = row?.get(FiscalYearCloseTable.requestedBy) == current.memberId
        val nextToClose = year == oldest && year < OrganizationTimeZone.today().year
        return FiscalYearRowDto(
            year = year,
            state = state,
            version = row?.get(FiscalYearCloseTable.version),
            postedCount = posted,
            draftCount = drafts,
            requestedByDisplayName = row?.get(FiscalYearCloseTable.requestedBy)?.let { names[it] },
            requestedAt = row?.get(FiscalYearCloseTable.requestedAt),
            requestNote = row?.get(FiscalYearCloseTable.requestNote),
            confirmedByDisplayName = row?.get(FiscalYearCloseTable.confirmedBy)?.let { names[it] },
            confirmedAt = row?.get(FiscalYearCloseTable.confirmedAt),
            reopenedByDisplayName = row?.get(FiscalYearCloseTable.reopenedBy)?.let { names[it] },
            reopenedAt = row?.get(FiscalYearCloseTable.reopenedAt),
            reopenReason = row?.get(FiscalYearCloseTable.reopenReason),
            canRequest = nextToClose && (state == FiscalYearState.OPEN || state == FiscalYearState.REOPENED),
            canConfirm = requested && !ownRequest && nextToClose,
            canReject = requested && !ownRequest,
            canWithdraw = requested && (ownRequest || current.role == AccountRole.ADMIN),
            canReopen =
                current.role == AccountRole.ADMIN && row != null && state == FiscalYearState.CLOSED && lockedThrough?.year == year,
        )
    }

    private fun firstDay(year: Int) = LocalDate(year, 1, 1)

    private fun lastDay(year: Int) = LocalDate(year, 12, 31)
}
