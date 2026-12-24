package network.lapis.cloud.server.governance.series

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTemplateItemTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.db.withSavepoint
import network.lapis.cloud.server.governance.session.MeetingSessionAudit
import network.lapis.cloud.server.governance.session.ProtocolApprovalItems
import network.lapis.cloud.server.pdf.formatGermanDate
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.MeetingCreationTrigger
import network.lapis.cloud.shared.domain.MeetingSeriesAuditKind
import network.lapis.cloud.shared.domain.MeetingSeriesAuditSnapshot
import network.lapis.cloud.shared.domain.MeetingSeriesStatus
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.ZoneId
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/** What one planning pass over one series did. */
internal sealed interface PlanOutcome {
    data class Created(
        val meetingId: Uuid,
    ) : PlanOutcome

    /** The series is not planned right now (paused, ended, committee inactive, a planned series Sitzung is still open, unknown id). */
    data object Skipped : PlanOutcome

    /** No slot is due yet (or the series has run out). */
    data object NotDue : PlanOutcome

    /** Another planner inserted the slot first (the UNIQUE (series_id, series_slot) fired). */
    data object LostRace : PlanOutcome
}

/**
 * V1.9.372 -- turns the next slot of ONE series into a Sitzung once its lead time is reached. One transaction per series:
 * series row `FOR UPDATE` -> invariant check (no open planner-created Sitzung) -> slot -> insert (+ template agenda) -> approval item -> audit LAST.
 *
 * Invariant: a series has at most ONE `PLANNED` Sitzung created by the planner (`trigger = TURNUS`); the next one appears only after it is HELD or
 * CANCELLED. Missed slots are never made up: the search starts at the later of the last slot and today.
 */
internal object MeetingSeriesPlanner {
    private const val SEARCH_HORIZON_EXTRA_DAYS = 400

    fun planOne(
        seriesId: Uuid,
        systemNow: LocalDateTime,
    ): PlanOutcome =
        transaction {
            val series =
                MeetingSeriesTable
                    .selectAll()
                    .where { MeetingSeriesTable.id eq seriesId }
                    .forUpdate()
                    .singleOrNull()
                    ?: return@transaction PlanOutcome.Skipped
            if (series[MeetingSeriesTable.status] != MeetingSeriesStatus.ACTIVE) return@transaction PlanOutcome.Skipped
            val committeeId = series[MeetingSeriesTable.committeeId]
            val committeeActive =
                CommitteeTable
                    .select(CommitteeTable.active)
                    .where { CommitteeTable.id eq committeeId }
                    .singleOrNull()
                    ?.get(CommitteeTable.active) == true
            if (!committeeActive) return@transaction PlanOutcome.Skipped
            val openPlanned =
                MeetingTable
                    .select(MeetingTable.id)
                    .where {
                        (MeetingTable.seriesId eq seriesId) and
                            (MeetingTable.trigger eq MeetingCreationTrigger.TURNUS) and
                            (MeetingTable.status eq MeetingStatus.PLANNED)
                    }.limit(1)
                    .count() > 0
            if (openPlanned) return@transaction PlanOutcome.Skipped

            val today = OrganizationTimeZone.dateOf(systemNow)
            val zone = ZoneId.of(OrganizationTimeZone.current().id)
            val dtstart = series[MeetingSeriesTable.dtstart]
            val leadDays = series[MeetingSeriesTable.leadDays]
            val last =
                MeetingTable
                    .select(MeetingTable.id, MeetingTable.seriesSlot)
                    .where { MeetingTable.seriesId eq seriesId }
                    .orderBy(MeetingTable.seriesSlot to SortOrder.DESC)
                    .limit(1)
                    .singleOrNull()
            val after = last?.get(MeetingTable.seriesSlot) ?: dtstart.toJavaLocalDateTime().minusMinutes(1).toKotlinLocalDateTime()
            val slot =
                MeetingSeriesRule.nextSlot(
                    body = series[MeetingSeriesTable.rrule],
                    dtstart = dtstart,
                    zone = zone,
                    after = after,
                    today = today,
                    horizonDays = leadDays + SEARCH_HORIZON_EXTRA_DAYS,
                ) ?: return@transaction PlanOutcome.NotDue
            if (slot.date.minus(leadDays, DateTimeUnit.DAY) > today) return@transaction PlanOutcome.NotDue
            val endsOn = series[MeetingSeriesTable.endsOn]
            if (endsOn != null && slot.date > endsOn) return@transaction PlanOutcome.NotDue

            val chair = activeMemberOrNull(series[MeetingSeriesTable.defaultChairMemberId])
            val minuteTaker = activeMemberOrNull(series[MeetingSeriesTable.defaultMinuteTakerMemberId])
            val noticeDays = series[MeetingSeriesTable.noticeDays]
            val template =
                MeetingSeriesTemplateItemTable
                    .selectAll()
                    .where { MeetingSeriesTemplateItemTable.seriesId eq seriesId }
                    .orderBy(MeetingSeriesTemplateItemTable.position to SortOrder.ASC)
                    .toList()
            val created =
                try {
                    withSavepoint(name = "meeting_series_slot") {
                        val meetingId =
                            MeetingCreation.insert(
                                committeeId = committeeId,
                                title = "${series[MeetingSeriesTable.titleTemplate]} – ${formatGermanDate(slot.date)}",
                                scheduledAt = slot,
                                location = series[MeetingSeriesTable.defaultLocation],
                                format = series[MeetingSeriesTable.defaultFormat],
                                calledBy = null,
                                chair = chair,
                                minuteTaker = minuteTaker,
                                trigger = MeetingCreationTrigger.TURNUS,
                                seriesId = seriesId,
                                seriesSlot = slot,
                                previousMeetingId = last?.get(MeetingTable.id),
                                noticeDeadline = noticeDays?.let { slot.date.minus(it, DateTimeUnit.DAY) },
                                motionDeadline = MotionDeadline.forSlot(series = series, at = slot),
                                now = systemNow,
                            )
                        // Position 1 stays free for the approval item of the previous Protokoll (ProtocolApprovalItems puts it first).
                        template.forEach { item ->
                            AgendaItemTable.insert {
                                it[AgendaItemTable.id] = Uuid.random()
                                it[AgendaItemTable.meetingId] = meetingId
                                it[position] = item[MeetingSeriesTemplateItemTable.position] + 1
                                it[title] = item[MeetingSeriesTemplateItemTable.title]
                                it[description] = item[MeetingSeriesTemplateItemTable.description]
                                // V1.9.386: the "Sonstiges" template item is the LAST template item (normalised on save), so it stays last.
                                it[kind] = item[MeetingSeriesTemplateItemTable.kind]
                            }
                        }
                        meetingId
                    }
                } catch (e: Exception) {
                    if (e.isUniqueViolation()) {
                        logger.info { "meeting series $seriesId: slot already planned by another planner" }
                        return@transaction PlanOutcome.LostRace
                    }
                    throw e
                }
            // Audit entries LAST (the chain lock): first the approval-item entries, then the series entry.
            ProtocolApprovalItems.onMeetingCreated(created).forEach { MeetingSessionAudit.recordSystem(it) }
            MeetingSeriesAudit.record(
                actor = null,
                snapshot =
                    MeetingSeriesAuditSnapshot(
                        kind = MeetingSeriesAuditKind.MEETING_CREATED_BY_SYSTEM,
                        seriesId = seriesId.toString(),
                        committeeId = committeeId.toString(),
                        status = series[MeetingSeriesTable.status],
                        leadDays = leadDays,
                        noticeDays = noticeDays,
                        reminderDays = series[MeetingSeriesTable.reminderDays],
                        defaultFormat = series[MeetingSeriesTable.defaultFormat],
                        templateItemCount = template.size,
                        createdMeetingId = created.toString(),
                        seriesSlot = slot,
                    ),
            )
            PlanOutcome.Created(created)
        }

    /** The member id when it belongs to an ACTIVE member (a default seat holder must still be one), else `null`. */
    private fun activeMemberOrNull(memberId: Uuid?): Uuid? {
        if (memberId == null) return null
        return MemberTable
            .select(MemberTable.id)
            .where { (MemberTable.id eq memberId) and (MemberTable.status inList listOf(MemberStatus.ACTIVE)) }
            .singleOrNull()
            ?.get(MemberTable.id)
    }
}
