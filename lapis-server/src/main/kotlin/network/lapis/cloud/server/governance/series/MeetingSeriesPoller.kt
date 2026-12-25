package network.lapis.cloud.server.governance.series

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Job
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDispatchTable
import network.lapis.cloud.server.mail.MeetingInvitationReminderMailer
import network.lapis.cloud.server.mail.MeetingInvitationReminderNotification
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.MeetingAuditKind
import network.lapis.cloud.shared.domain.MeetingAuditSnapshot
import network.lapis.cloud.shared.domain.MeetingStatus
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

private const val DISPATCH_LOOKUP_CHUNK = 500

/**
 * V1.9.372 -- application-scoped poller of the meeting series, modelled on `DunningPoller`: ONE coroutine (`SupervisorJob() + Dispatchers.IO`),
 * `while (isActive) { tick(); delay(interval) }`, [tick] public and exception-safe on two levels (whole pass + each row), [start]/[stop]
 * idempotent, NO in-memory state (every pass queries its candidates fresh -- restart reconciliation). Enable on exactly ONE instance
 * (`LAPIS_MEETING_SERIES_POLLER_ENABLED`); the DB switch `organization_settings.meeting_series_enabled` is the second gate.
 *
 * Phase A plans the next Sitzung of every ACTIVE series ([MeetingSeriesPlanner]). Phase B reminds the leadership once that the invitation of a
 * planned Sitzung is due (reminder day reached, no invitation record yet). The reminder mail is offered AFTER the transaction that marked it as
 * sent: at most once (a crash between commit and enqueue loses the reminder, never doubles it) -- a mail must never be sent from inside a
 * retried transaction block.
 */
class MeetingSeriesPoller(
    private val config: MeetingSeriesConfig,
    private val mailer: MeetingInvitationReminderMailer,
    private val clock: () -> LocalDateTime = { DbClock.nowLocalDateTime() },
    // V1.9.376 -- phase E: dispatches the invitation of a Sitzung of a series with `auto_invitation_enabled` (never sends itself). `null` = phase E off.
    private val automaticInvitation: ((meetingId: Uuid, today: LocalDate) -> Uuid?)? = null,
) {
    private val scope = pollerScope("MeetingSeriesPoller")
    private val liveness = PollerLiveness(name = "MeetingSeriesPoller", expectedInterval = { config.pollIntervalSeconds.seconds })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "MeetingSeriesPoller", scope = scope, liveness = liveness) { stop() }
    private var loopJob: Job? = null

    /** Fairness cursor of phase A: the last series id of the previous batch (`null` = start over). Only an ordering aid, safe to lose on restart. */
    @Volatile private var phaseACursor: Uuid? = null

    /** Same fairness cursor for phase D (series with a term election lead). */
    @Volatile private var phaseDCursor: Uuid? = null

    /** Idempotent -- a second call while already running is a no-op. */
    fun start() {
        if (loopJob != null) return
        loopJob = scope.launchPollerLoop(liveness = liveness, interval = { config.pollIntervalSeconds.seconds }) { tick() }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
    }

    /** One pass; a complete no-op while the instance switch is off. Never throws. */
    fun tick() {
        try {
            val enabled = transaction { MeetingSeriesSwitch.load() }
            if (!enabled) return
            val systemNow = clock()
            runPhaseA(systemNow)
            runPhaseB(systemNow)
            runPhaseC(systemNow)
            runPhaseD(systemNow)
            runPhaseE(systemNow)
        } catch (e: Exception) {
            logger.warn { "meeting series tick failed: ${e::class.simpleName}" }
        }
    }

    private fun runPhaseA(systemNow: LocalDateTime) {
        // A planned series stays ACTIVE and would stay in a plain "first N by id" list forever (starving the rest), so the batches walk the ids
        // by keyset: the next tick continues after the last id of this one and wraps around once the end is reached.
        val cursor = phaseACursor
        val ids =
            transaction {
                MeetingSeriesTable
                    .select(MeetingSeriesTable.id)
                    .where {
                        val active = MeetingSeriesTable.status eq network.lapis.cloud.shared.domain.MeetingSeriesStatus.ACTIVE
                        if (cursor == null) active else active and (MeetingSeriesTable.id greater cursor)
                    }.orderBy(MeetingSeriesTable.id to SortOrder.ASC)
                    .limit(config.maxPerTick)
                    .map { it[MeetingSeriesTable.id] }
            }
        phaseACursor = if (ids.size < config.maxPerTick) null else ids.last()
        for (id in ids) {
            try {
                val outcome = MeetingSeriesPlanner.planOne(seriesId = id, systemNow = systemNow)
                if (outcome is PlanOutcome.Created) logger.info { "meeting series $id: planned meeting ${outcome.meetingId}" }
            } catch (e: Exception) {
                // One broken series (e.g. a tampered rule) never stops the others. Ids only: no rule text, no names.
                logger.warn { "meeting series $id: planning failed: ${e::class.simpleName}" }
            }
        }
    }

    /** Phase C (V1.9.375): minority requests -- expire the old OPEN ones, mark the REACHED ones whose convene deadline is near. One transaction each. */
    private fun runPhaseC(systemNow: LocalDateTime) {
        val today = OrganizationTimeZone.dateOf(systemNow)
        val ids =
            try {
                transaction { MeetingMinorityOperations.housekeepingCandidates(today = today, limit = config.maxPerTick) }
            } catch (e: Exception) {
                logger.warn { "minority housekeeping scan failed: ${e::class.simpleName}" }
                return
            }
        for (id in ids) {
            try {
                transaction { MeetingMinorityOperations.housekeeping(requestId = id, now = systemNow) }
            } catch (e: Exception) {
                logger.warn { "minority request $id: housekeeping failed: ${e::class.simpleName}" }
            }
        }
    }

    /** Phase D (V1.9.375): term-election preparation item for series with `term_election_lead_days`. */
    private fun runPhaseD(systemNow: LocalDateTime) {
        val cursor = phaseDCursor
        val ids =
            try {
                transaction {
                    MeetingSeriesTable
                        .select(MeetingSeriesTable.id)
                        .where {
                            val base =
                                (MeetingSeriesTable.status eq network.lapis.cloud.shared.domain.MeetingSeriesStatus.ACTIVE) and
                                    MeetingSeriesTable.termElectionLeadDays.isNotNull()
                            if (cursor == null) base else base and (MeetingSeriesTable.id greater cursor)
                        }.orderBy(MeetingSeriesTable.id to SortOrder.ASC)
                        .limit(config.maxPerTick)
                        .map { it[MeetingSeriesTable.id] }
                }
            } catch (e: Exception) {
                logger.warn { "term election scan failed: ${e::class.simpleName}" }
                return
            }
        phaseDCursor = if (ids.size < config.maxPerTick) null else ids.last()
        for (id in ids) {
            try {
                if (MeetingTermElection.runOne(
                        seriesId = id,
                        systemNow = systemNow,
                    )
                ) {
                    logger.info { "meeting series $id: election preparation item added" }
                }
            } catch (e: Exception) {
                logger.warn { "meeting series $id: term election failed: ${e::class.simpleName}" }
            }
        }
    }

    private fun runPhaseB(systemNow: LocalDateTime) {
        val today = OrganizationTimeZone.dateOf(systemNow)
        val candidates =
            transaction {
                (MeetingTable innerJoin MeetingSeriesTable)
                    .select(MeetingTable.id, MeetingTable.noticeDeadline, MeetingSeriesTable.reminderDays, MeetingTable.scheduledAt)
                    .where {
                        (MeetingTable.status eq MeetingStatus.PLANNED) and
                            (MeetingTable.scheduledAt greaterEq LocalDateTime(today, LocalTime(0, 0))) and
                            MeetingTable.noticeDeadline.isNotNull() and
                            MeetingTable.invitationConfirmedAt.isNull() and
                            MeetingTable.invitationReminderSentAt.isNull()
                    }.orderBy(MeetingTable.id to SortOrder.ASC)
                    .filter { row ->
                        val deadline = row[MeetingTable.noticeDeadline] ?: return@filter false
                        row[MeetingTable.scheduledAt].date >= today &&
                            today >= deadline.minus(row[MeetingSeriesTable.reminderDays], DateTimeUnit.DAY)
                    }.map { it[MeetingTable.id] }
                    .withoutDispatch()
                    .take(config.maxPerTick)
            }
        for (meetingId in candidates) {
            try {
                val notification = markReminderSent(meetingId = meetingId, systemNow = systemNow, today = today)
                // AFTER the commit: at most once. A failing mailer is logged by the adapter and never undoes the mark.
                if (notification != null) mailer.sendReminder(notification)
            } catch (e: Exception) {
                logger.warn { "meeting $meetingId: invitation reminder failed: ${e::class.simpleName}" }
            }
        }
    }

    /**
     * Phase E (V1.9.376): dispatches the invitation of a Sitzung of a series with an automatic dispatch, [MeetingSeriesTable.autoInvitationBufferDays]
     * before the notice deadline up to the deadline itself. The scan is only a pre-filter; every condition is re-checked under the locks in
     * `MeetingInvitationDispatcher.dispatchAutomatic`. One transaction per Sitzung, an exception only skips that Sitzung (id logged, no names).
     */
    private fun runPhaseE(systemNow: LocalDateTime) {
        val dispatch = automaticInvitation ?: return
        val today = OrganizationTimeZone.dateOf(systemNow)
        val candidates =
            try {
                transaction {
                    (MeetingTable innerJoin MeetingSeriesTable)
                        .select(
                            MeetingTable.id,
                            MeetingTable.noticeDeadline,
                            MeetingSeriesTable.autoInvitationBufferDays,
                            MeetingTable.scheduledAt,
                        ).where {
                            (MeetingTable.status eq MeetingStatus.PLANNED) and
                                (MeetingSeriesTable.status eq network.lapis.cloud.shared.domain.MeetingSeriesStatus.ACTIVE) and
                                (MeetingSeriesTable.autoInvitationEnabled eq true) and
                                MeetingTable.noticeDeadline.isNotNull() and
                                MeetingTable.invitationConfirmedAt.isNull()
                        }.orderBy(MeetingTable.id to SortOrder.ASC)
                        .filter { row ->
                            val deadline = row[MeetingTable.noticeDeadline] ?: return@filter false
                            today <= deadline &&
                                today >= deadline.minus(row[MeetingSeriesTable.autoInvitationBufferDays], DateTimeUnit.DAY) &&
                                row[MeetingTable.scheduledAt].date >= today
                        }.map { it[MeetingTable.id] }
                        .withoutDispatch()
                        .take(config.maxPerTick)
                }
            } catch (e: Exception) {
                logger.warn { "automatic invitation scan failed: ${e::class.simpleName}" }
                return
            }
        for (meetingId in candidates) {
            try {
                val dispatchId = dispatch(meetingId, today)
                if (dispatchId != null) logger.info { "meeting $meetingId: invitation dispatch $dispatchId queued automatically" }
            } catch (e: Exception) {
                logger.warn { "meeting $meetingId: automatic invitation failed: ${e::class.simpleName}" }
            }
        }
    }

    /** Keeps only the Sitzungen without ANY invitation dispatch (manual or automatic). Must run inside a transaction. */
    private fun List<Uuid>.withoutDispatch(): List<Uuid> {
        if (isEmpty()) return this
        val dispatched =
            chunked(DISPATCH_LOOKUP_CHUNK)
                .flatMap { chunk ->
                    MeetingInvitationDispatchTable
                        .select(MeetingInvitationDispatchTable.meetingId)
                        .where { MeetingInvitationDispatchTable.meetingId inList chunk }
                        .map { it[MeetingInvitationDispatchTable.meetingId] }
                }.toSet()
        return filter { it !in dispatched }
    }

    /** Re-checks the conditions under the row lock, sets the mark, resolves the recipients and audits (LAST). `null` = nothing to send. */
    private fun markReminderSent(
        meetingId: Uuid,
        systemNow: LocalDateTime,
        today: kotlinx.datetime.LocalDate,
    ): MeetingInvitationReminderNotification? =
        transaction {
            val row =
                MeetingTable
                    .selectAll()
                    .where { MeetingTable.id eq meetingId }
                    .forUpdate()
                    .singleOrNull() ?: return@transaction null
            val deadline = row[MeetingTable.noticeDeadline]
            if (row[MeetingTable.status] != MeetingStatus.PLANNED ||
                deadline == null ||
                row[MeetingTable.invitationConfirmedAt] != null ||
                row[MeetingTable.invitationReminderSentAt] != null ||
                row[MeetingTable.scheduledAt].date < today
            ) {
                return@transaction null
            }
            MeetingTable.update({ MeetingTable.id eq meetingId }) { it[invitationReminderSentAt] = systemNow }
            val committeeId = row[MeetingTable.committeeId]
            val recipients =
                MeetingInvitationReminderRecipients.resolve(
                    committeeId = committeeId,
                    chairMemberId = row[MeetingTable.chairMemberId],
                    today = today,
                )
            val committeeName =
                CommitteeTable
                    .select(
                        CommitteeTable.name,
                    ).where { CommitteeTable.id eq committeeId }
                    .single()[CommitteeTable.name]
            MeetingAudit.record(
                actor = null,
                snapshot =
                    MeetingAuditSnapshot(
                        kind = MeetingAuditKind.INVITATION_REMINDER_SENT,
                        meetingId = meetingId.toString(),
                        committeeId = committeeId.toString(),
                        seriesId = row[MeetingTable.seriesId]?.toString(),
                        recipientCount = recipients.size,
                    ),
            )
            if (recipients.isEmpty()) {
                null
            } else {
                MeetingInvitationReminderNotification(
                    meetingId = meetingId,
                    committeeName = committeeName,
                    scheduledAt = row[MeetingTable.scheduledAt],
                    noticeDeadline = deadline,
                    today = today,
                    recipientEmails = recipients,
                )
            }
        }
}
