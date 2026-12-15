package network.lapis.cloud.server.governance.series

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.plus
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeMembershipTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.db.withSavepoint
import network.lapis.cloud.server.pdf.formatGermanDate
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AgendaItemKind
import network.lapis.cloud.shared.domain.MeetingAuditKind
import network.lapis.cloud.shared.domain.MeetingAuditSnapshot
import network.lapis.cloud.shared.domain.MeetingSeriesStatus
import network.lapis.cloud.shared.domain.MeetingStatus
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/**
 * V1.9.375 (wave 3) -- term-election lead: `term_election_lead_days` before the earliest seat term (`committee_membership.until`) of the committee
 * ends, the next PLANNED Sitzung that still takes place before that day gets an election-preparation agenda item
 * ([AgendaItemKind.ELECTION_PREP], by the system). Exactly once per (series, term end): `meeting_series_term_notice` UNIQUE is the guard, the
 * insert of notice and item share one savepoint. When no suitable Sitzung exists yet nothing is recorded, so the next pass tries again.
 */
internal object MeetingTermElection {
    /** One pass over one series; `true` when an item was added. */
    fun runOne(
        seriesId: Uuid,
        systemNow: LocalDateTime,
    ): Boolean =
        transaction {
            val series =
                MeetingSeriesTable
                    .selectAll()
                    .where { MeetingSeriesTable.id eq seriesId }
                    .forUpdate()
                    .singleOrNull()
                    ?: return@transaction false
            val lead = series[MeetingSeriesTable.termElectionLeadDays] ?: return@transaction false
            if (series[MeetingSeriesTable.status] != MeetingSeriesStatus.ACTIVE) return@transaction false
            val committeeId = series[MeetingSeriesTable.committeeId]
            val active =
                CommitteeTable
                    .select(
                        CommitteeTable.active,
                    ).where { CommitteeTable.id eq committeeId }
                    .singleOrNull()
                    ?.get(CommitteeTable.active)
            if (active != true) return@transaction false
            val today = OrganizationTimeZone.dateOf(systemNow)
            val termEnd =
                CommitteeMembershipTable
                    .select(CommitteeMembershipTable.until)
                    .where {
                        (CommitteeMembershipTable.committeeId eq committeeId) and
                            (CommitteeMembershipTable.until greaterEq today) and
                            (CommitteeMembershipTable.until lessEq today.plus(lead, DateTimeUnit.DAY))
                    }.mapNotNull { it[CommitteeMembershipTable.until] }
                    .minOrNull() ?: return@transaction false
            val handled =
                MeetingSeriesTermNoticeTable
                    .select(MeetingSeriesTermNoticeTable.id)
                    .where { (MeetingSeriesTermNoticeTable.seriesId eq seriesId) and (MeetingSeriesTermNoticeTable.termEnd eq termEnd) }
                    .limit(1)
                    .count() > 0
            if (handled) return@transaction false
            val target =
                MeetingTable
                    .selectAll()
                    .where {
                        (MeetingTable.committeeId eq committeeId) and
                            (MeetingTable.status eq MeetingStatus.PLANNED) and
                            (MeetingTable.scheduledAt greaterEq kotlinx.datetime.LocalDateTime(today, kotlinx.datetime.LocalTime(0, 0))) and
                            (
                                MeetingTable.scheduledAt lessEq
                                    kotlinx.datetime.LocalDateTime(
                                        termEnd,
                                        kotlinx.datetime.LocalTime(23, 59, 59),
                                    )
                            )
                    }.orderBy(MeetingTable.scheduledAt to SortOrder.ASC, MeetingTable.id to SortOrder.ASC)
                    .limit(1)
                    .forUpdate()
                    .singleOrNull() ?: return@transaction false
            val meetingId = target[MeetingTable.id]
            val position =
                (
                    AgendaItemTable
                        .select(AgendaItemTable.position)
                        .where { AgendaItemTable.meetingId eq meetingId }
                        .maxOfOrNull { it[AgendaItemTable.position] } ?: 0
                ) + 1
            val itemId = Uuid.random()
            try {
                withSavepoint(name = "meeting_term_election") {
                    MeetingSeriesTermNoticeTable.insert {
                        it[MeetingSeriesTermNoticeTable.id] = Uuid.random()
                        it[MeetingSeriesTermNoticeTable.seriesId] = seriesId
                        it[MeetingSeriesTermNoticeTable.termEnd] = termEnd
                        it[agendaItemId] = itemId
                        it[createdAt] = systemNow
                    }
                    AgendaItemTable.insert {
                        it[AgendaItemTable.id] = itemId
                        it[AgendaItemTable.meetingId] = meetingId
                        it[AgendaItemTable.position] = position
                        it[title] = "Vorbereitung der Wahl: Amtszeiten enden am ${formatGermanDate(termEnd)}"
                        it[description] = null
                        it[kind] = AgendaItemKind.ELECTION_PREP
                    }
                }
            } catch (e: Exception) {
                if (e.isUniqueViolation()) return@transaction false
                throw e
            }
            MeetingAudit.record(
                actor = null,
                snapshot =
                    MeetingAuditSnapshot(
                        kind = MeetingAuditKind.ELECTION_PREP_ADDED,
                        meetingId = meetingId.toString(),
                        committeeId = committeeId.toString(),
                        seriesId = seriesId.toString(),
                        triggerSourceId = itemId.toString(),
                    ),
            )
            true
        }
}
