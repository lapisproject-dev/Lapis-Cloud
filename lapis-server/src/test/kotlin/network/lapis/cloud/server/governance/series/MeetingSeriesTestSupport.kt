package network.lapis.cloud.server.governance.series

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTemplateItemTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.governance.session.SessionFixture
import network.lapis.cloud.server.mail.MeetingInvitationReminderMailer
import network.lapis.cloud.server.mail.MeetingInvitationReminderNotification
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MeetingCreationTrigger
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingSeriesKind
import network.lapis.cloud.shared.domain.MeetingSeriesStatus
import network.lapis.cloud.shared.domain.MeetingStatus
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/** One row of the Sitzungen a series created. */
internal data class SeriesMeeting(
    val id: Uuid,
    val title: String,
    val status: MeetingStatus,
    val trigger: MeetingCreationTrigger?,
    val calledBy: Uuid?,
    val previous: Uuid?,
    val slot: LocalDateTime?,
    val noticeDeadline: LocalDate?,
    val chair: Uuid?,
)

/** Throwaway committee/people (via [SessionFixture]) plus the series rows of a test; [cleanup] removes everything again. */
internal class SeriesFixture {
    val fx = SessionFixture()
    val seriesIds = mutableListOf<Uuid>()

    fun newSeries(
        committee: Uuid,
        rrule: String = "FREQ=WEEKLY;INTERVAL=1;BYDAY=TU",
        dtstart: LocalDateTime = LocalDateTime(2027, 1, 5, 19, 0),
        leadDays: Int = 14,
        noticeDays: Int? = 7,
        reminderDays: Int = 3,
        endsOn: LocalDate? = null,
        status: MeetingSeriesStatus = MeetingSeriesStatus.ACTIVE,
        chair: CurrentMember? = null,
        minuteTaker: CurrentMember? = null,
        template: List<String> = emptyList(),
        titleTemplate: String = "Vorstandssitzung",
        motionDeadlineDays: Int? = null,
        autoInvitation: Boolean = false,
        autoBufferDays: Int = 2,
    ): Uuid {
        val id = Uuid.random()
        transaction {
            MeetingSeriesTable.insert {
                it[MeetingSeriesTable.id] = id
                it[committeeId] = committee
                it[kind] = MeetingSeriesKind.ORDINARY
                it[MeetingSeriesTable.titleTemplate] = titleTemplate
                it[MeetingSeriesTable.rrule] = rrule
                it[MeetingSeriesTable.dtstart] = dtstart
                it[MeetingSeriesTable.endsOn] = endsOn
                it[MeetingSeriesTable.leadDays] = leadDays
                it[MeetingSeriesTable.noticeDays] = noticeDays
                it[MeetingSeriesTable.reminderDays] = reminderDays
                it[defaultLocation] = "Vereinsheim"
                it[defaultFormat] = MeetingFormat.IN_PERSON
                it[defaultChairMemberId] = chair?.memberId
                it[defaultMinuteTakerMemberId] = minuteTaker?.memberId
                it[MeetingSeriesTable.status] = status
                it[MeetingSeriesTable.motionDeadlineDays] = motionDeadlineDays
                it[autoInvitationEnabled] = autoInvitation
                it[autoInvitationBufferDays] = autoBufferDays
                it[createdBy] = null
                it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                it[updatedAt] = LocalDateTime(2026, 1, 1, 0, 0)
            }
            template.forEachIndexed { index, title ->
                MeetingSeriesTemplateItemTable.insert {
                    it[MeetingSeriesTemplateItemTable.id] = Uuid.random()
                    it[MeetingSeriesTemplateItemTable.seriesId] = id
                    it[position] = index + 1
                    it[MeetingSeriesTemplateItemTable.title] = title
                    it[description] = null
                }
            }
        }
        seriesIds += id
        return id
    }

    fun meetingsOf(seriesId: Uuid): List<SeriesMeeting> =
        transaction {
            MeetingTable
                .selectAll()
                .where { MeetingTable.seriesId eq seriesId }
                .orderBy(MeetingTable.seriesSlot to SortOrder.ASC)
                .map {
                    SeriesMeeting(
                        id = it[MeetingTable.id],
                        title = it[MeetingTable.title],
                        status = it[MeetingTable.status],
                        trigger = it[MeetingTable.trigger],
                        calledBy = it[MeetingTable.calledBy],
                        previous = it[MeetingTable.previousMeetingId],
                        slot = it[MeetingTable.seriesSlot],
                        noticeDeadline = it[MeetingTable.noticeDeadline],
                        chair = it[MeetingTable.chairMemberId],
                    )
                }
        }

    fun setSeriesStatus(
        seriesId: Uuid,
        status: MeetingSeriesStatus,
    ) = transaction { MeetingSeriesTable.update({ MeetingSeriesTable.id eq seriesId }) { it[MeetingSeriesTable.status] = status } }

    fun setMeetingStatus(
        meetingId: Uuid,
        status: MeetingStatus,
    ) = transaction { MeetingTable.update({ MeetingTable.id eq meetingId }) { it[MeetingTable.status] = status } }

    /** The after-snapshots of the audit entries of [type] for [entityId], oldest first. */
    fun audits(
        type: AuditEntityType,
        entityId: Uuid,
    ): List<String> =
        transaction {
            AuditLogEntryTable
                .selectAll()
                .where { (AuditLogEntryTable.entityType eq type) and (AuditLogEntryTable.entityId eq entityId) }
                .orderBy(AuditLogEntryTable.sequenceNumber)
                .mapNotNull { it[AuditLogEntryTable.afterSnapshot] }
        }

    fun cleanup() {
        transaction {
            val meetings = MeetingTable.select(MeetingTable.id).where { MeetingTable.seriesId inList seriesIds }.map { it[MeetingTable.id] }
            fx.meetingIds += meetings
            MeetingTable.update({ MeetingTable.id inList fx.meetingIds }) {
                it[seriesId] = null
                it[seriesSlot] = null
                it[invitationConfirmedAt] = null
                it[invitationConfirmedBy] = null
            }
            MeetingSeriesTemplateItemTable.deleteWhere { MeetingSeriesTemplateItemTable.seriesId inList seriesIds }
            MeetingSeriesTable.deleteWhere { MeetingSeriesTable.id inList seriesIds }
        }
        fx.cleanup()
    }
}

/** Records the reminder mails; remembers whether a transaction was open while it was called (it must never be). */
internal class RecordingReminderMailer : MeetingInvitationReminderMailer {
    val sent = mutableListOf<MeetingInvitationReminderNotification>()
    var calledInsideTransaction = false

    override fun sendReminder(notification: MeetingInvitationReminderNotification) {
        if (TransactionManager.currentOrNull() != null) calledInsideTransaction = true
        sent += notification
    }
}
