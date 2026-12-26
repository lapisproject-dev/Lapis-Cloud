package network.lapis.cloud.server.notice

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.db.generated.EventRegistrationTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.db.generated.EventVolunteerShiftTable
import network.lapis.cloud.server.db.generated.EventVolunteerSignupTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.SystemicConsensusTable
import network.lapis.cloud.server.db.generated.VoteTable
import network.lapis.cloud.server.governance.deadline.DecisionDeadline
import network.lapis.cloud.server.governance.deadline.DecisionKind
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDeliveryTable
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDispatchTable
import network.lapis.cloud.server.governance.invitation.MeetingInvitationMailSwitch
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentPolicy
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentSwitch
import network.lapis.cloud.server.mail.DECISION_OPENED_PURPOSE
import network.lapis.cloud.server.mail.DECISION_REMINDER_PURPOSE
import network.lapis.cloud.server.mail.EVENT_REMINDER_PURPOSE
import network.lapis.cloud.server.mail.MEETING_REMINDER_PURPOSE
import network.lapis.cloud.server.mail.SHIFT_REMINDER_PURPOSE
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.ElectionStatus
import network.lapis.cloud.shared.domain.EventRegistrationStatus
import network.lapis.cloud.shared.domain.EventStatus
import network.lapis.cloud.shared.domain.EventVolunteerShiftStatus
import network.lapis.cloud.shared.domain.EventVolunteerSignupStatus
import network.lapis.cloud.shared.domain.MeetingInvitationDeliveryStatus
import network.lapis.cloud.shared.domain.MeetingRsvpAnswer
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.NotificationChannel
import network.lapis.cloud.shared.domain.SystemicConsensusStatus
import network.lapis.cloud.shared.domain.VoteStatus
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/** What the worker does with one claimed notice, decided from the CURRENT state. `null` from [NoticeContentResolver] = nothing to send. */
internal data class NoticeAction(
    /** The address and the text of the mail, or `null`: no mail for this recipient. */
    val mail: PreparedMail?,
    /** The member to notify by push, or `null` (guests never get push). */
    val pushMemberId: Uuid?,
    /** Class A: after this instant the push is worthless. */
    val deliverUntil: LocalDateTime,
)

internal data class PreparedMail(
    val to: String,
    val subject: String,
    val body: String,
    val purpose: String,
)

/**
 * V1.9.396 -- re-checks at send time that the notice is still wanted (subject still open or planned and not moved, recipient still
 * entitled, own switches) and renders the text. Must run inside a transaction. Returns `null` when nothing may be sent.
 */
internal class NoticeContentResolver(
    private val votingRightPolicy: VotingRightPolicy,
    private val publicBaseUrl: () -> String,
    private val language: () -> String,
) {
    fun resolve(
        notice: ClaimedNotice,
        now: LocalDateTime,
    ): NoticeAction? =
        when (notice.kind) {
            NoticeKind.DECISION_OPENED, NoticeKind.DECISION_REMINDER -> decision(notice = notice, now = now)
            NoticeKind.MEETING_REMINDER -> meeting(notice)
            NoticeKind.EVENT_REMINDER -> event(notice)
            NoticeKind.SHIFT_REMINDER -> shift(notice)
        }

    private data class Subject(
        val title: String,
        val meetingId: Uuid,
        val closesAt: LocalDateTime?,
    )

    private fun openDecision(notice: ClaimedNotice): Subject? {
        val kind = notice.decisionKind ?: return null
        val subject =
            when (kind) {
                DecisionKind.VOTE ->
                    VoteTable
                        .selectAll()
                        .where { VoteTable.id eq notice.refId }
                        .singleOrNull()
                        ?.takeIf { it[VoteTable.status] == VoteStatus.OPEN }
                        ?.let {
                            Subject(
                                title = it[VoteTable.title],
                                meetingId = it[VoteTable.meetingId],
                                closesAt = it[VoteTable.closesAt],
                            )
                        }
                DecisionKind.ELECTION ->
                    ElectionTable
                        .selectAll()
                        .where { ElectionTable.id eq notice.refId }
                        .singleOrNull()
                        ?.takeIf { it[ElectionTable.status] == ElectionStatus.OPEN }
                        ?.let {
                            Subject(
                                title = it[ElectionTable.title],
                                meetingId = it[ElectionTable.meetingId],
                                closesAt = it[ElectionTable.closesAt],
                            )
                        }
                DecisionKind.CONSENSUS ->
                    SystemicConsensusTable
                        .selectAll()
                        .where { SystemicConsensusTable.id eq notice.refId }
                        .singleOrNull()
                        ?.takeIf {
                            it[SystemicConsensusTable.status] == SystemicConsensusStatus.RATING &&
                                it[SystemicConsensusTable.round].toString() == notice.refSlot
                        }?.let {
                            Subject(
                                title = it[SystemicConsensusTable.title],
                                meetingId = it[SystemicConsensusTable.meetingId],
                                closesAt = it[SystemicConsensusTable.closesAt],
                            )
                        }
            } ?: return null
        return subject.takeUnless { DecisionDeadline.isPastDeadline(closesAt = it.closesAt, wallNow = OrganizationTimeZone.wallNow()) }
    }

    private fun decision(
        notice: ClaimedNotice,
        now: LocalDateTime,
    ): NoticeAction? {
        val subject = openDecision(notice) ?: return null
        val member = member(notice.memberId ?: return null) ?: return null
        if (member[MemberTable.status] !in MemberStatusSets.ORGANIZATION_MEMBER || !votingRightPolicy.holds(member)) return null
        val meeting = MeetingTable.selectAll().where { MeetingTable.id eq subject.meetingId }.single()
        val committee =
            CommitteeTable
                .selectAll()
                .where { CommitteeTable.id eq meeting[MeetingTable.committeeId] }
                .single()[CommitteeTable.name]
        val reminder = notice.kind == NoticeKind.DECISION_REMINDER
        val mail =
            mailAddress(member = member, notice = notice)?.let { address ->
                val rendered =
                    NoticeMailTexts.decision(
                        language = language(),
                        reminder = reminder,
                        kind = notice.decisionKind!!,
                        organization = organizationName(),
                        committee = committee,
                        title = subject.title,
                        closesAt = subject.closesAt,
                        zone = OrganizationTimeZone.current().id,
                        link = link("/app#/meetings/${subject.meetingId}"),
                    )
                PreparedMail(
                    to = address,
                    subject = rendered.subject,
                    body = rendered.body,
                    purpose = if (reminder) DECISION_REMINDER_PURPOSE else DECISION_OPENED_PURPOSE,
                )
            }
        val latest = now.plusNotice(DAY)
        val deliverUntil = subject.closesAt?.let { minOf(wallToSystem(it), latest) } ?: latest
        return NoticeAction(mail = mail, pushMemberId = notice.memberId, deliverUntil = deliverUntil)
    }

    private fun meeting(notice: ClaimedNotice): NoticeAction? {
        val meeting = MeetingTable.selectAll().where { MeetingTable.id eq notice.refId }.singleOrNull() ?: return null
        val start = meeting[MeetingTable.scheduledAt]
        if (meeting[MeetingTable.status] != MeetingStatus.PLANNED || start.toString() != notice.refSlot) return null
        if (start <= OrganizationTimeZone.wallNow()) return null
        val memberId = notice.memberId ?: return null
        val member = member(memberId) ?: return null
        if (member[MemberTable.status] != MemberStatus.ACTIVE) return null
        if (MeetingRsvpStore.own(meetingId = notice.refId, memberId = memberId) == MeetingRsvpAnswer.NO) return null
        val mail =
            mailAddress(member = member, notice = notice)
                ?.takeIf { wasInvitedByMail(meetingId = notice.refId, member = member, start = start) }
                ?.let { address ->
                    val agenda =
                        AgendaItemTable
                            .select(AgendaItemTable.title)
                            .where { AgendaItemTable.meetingId eq notice.refId }
                            .orderBy(AgendaItemTable.position to SortOrder.ASC)
                            .map { it[AgendaItemTable.title] }
                    val rendered =
                        NoticeMailTexts.meeting(
                            language = language(),
                            organization = organizationName(),
                            title = meeting[MeetingTable.title],
                            startsAt = start,
                            zone = OrganizationTimeZone.current().id,
                            place = meeting[MeetingTable.location],
                            agenda = agenda,
                            link = link("/app#/meetings/${notice.refId}"),
                        )
                    PreparedMail(to = address, subject = rendered.subject, body = rendered.body, purpose = MEETING_REMINDER_PURPOSE)
                }
        return NoticeAction(mail = mail, pushMemberId = memberId, deliverUntil = wallToSystem(start))
    }

    /** By mail only who received the latest invitation mail in time and (if required) still consents. */
    private fun wasInvitedByMail(
        meetingId: Uuid,
        member: ResultRow,
        start: LocalDateTime,
    ): Boolean {
        if (!MeetingInvitationMailSwitch.load()) return false
        val dispatch =
            MeetingInvitationDispatchTable
                .selectAll()
                .where { MeetingInvitationDispatchTable.meetingId eq meetingId }
                .orderBy(MeetingInvitationDispatchTable.createdAt to SortOrder.DESC)
                .limit(1)
                .singleOrNull() ?: return false
        val sentAt =
            MeetingInvitationDeliveryTable
                .selectAll()
                .where {
                    (MeetingInvitationDeliveryTable.dispatchId eq dispatch[MeetingInvitationDispatchTable.id]) and
                        (MeetingInvitationDeliveryTable.memberId eq member[MemberTable.id]) and
                        (MeetingInvitationDeliveryTable.status eq MeetingInvitationDeliveryStatus.SENT)
                }.singleOrNull()
                ?.get(MeetingInvitationDeliveryTable.sentAt) ?: return false
        if (!AppointmentReminderPlanner.existedInTime(stamp = sentAt, start = start)) return false
        val settings = InvitationConsentSwitch.state()
        return InvitationConsentPolicy.gap(
            facts =
                InvitationConsentPolicy.MemberFacts(
                    memberId = member[MemberTable.id],
                    email = member[MemberTable.email],
                    emailVerified = member[MemberTable.emailVerifiedAt] != null,
                ),
            settings = settings,
            required = dispatch[MeetingInvitationDispatchTable.consentRequired] || settings.required,
        ) == null
    }

    private fun event(notice: ClaimedNotice): NoticeAction? {
        val event = EventTable.selectAll().where { EventTable.id eq notice.refId }.singleOrNull() ?: return null
        val start = event[EventTable.startsAt]
        if (event[EventTable.status] != EventStatus.PUBLISHED || start.toString() != notice.refSlot) return null
        if (start <= OrganizationTimeZone.wallNow()) return null
        val registrationId = notice.registrationId ?: return null
        val registration =
            EventRegistrationTable
                .selectAll()
                .where { EventRegistrationTable.id eq registrationId }
                .singleOrNull()
                ?.takeIf { it[EventRegistrationTable.status] == EventRegistrationStatus.CONFIRMED } ?: return null
        val memberId = registration[EventRegistrationTable.memberId]
        val address =
            if (memberId == null) {
                registration[EventRegistrationTable.guestEmail]?.takeIf { it.isNotBlank() }?.trim()
            } else {
                member(memberId)?.let { mailAddress(member = it, notice = notice) }
            }
        val mail =
            address?.let {
                val rendered =
                    NoticeMailTexts.event(
                        language = language(),
                        organization = organizationName(),
                        title = event[EventTable.title],
                        startsAt = start,
                        zone = OrganizationTimeZone.current().id,
                        place = event[EventTable.locationText],
                        link = link("/veranstaltung/${event[EventTable.slug]}"),
                        guest = memberId == null,
                    )
                PreparedMail(to = it, subject = rendered.subject, body = rendered.body, purpose = EVENT_REMINDER_PURPOSE)
            }
        return NoticeAction(mail = mail, pushMemberId = memberId, deliverUntil = wallToSystem(start))
    }

    private fun shift(notice: ClaimedNotice): NoticeAction? {
        val row =
            (EventVolunteerShiftTable innerJoin EventTable)
                .selectAll()
                .where { EventVolunteerShiftTable.id eq notice.refId }
                .singleOrNull() ?: return null
        val start = row[EventVolunteerShiftTable.startsAt]
        if (row[EventVolunteerShiftTable.status] != EventVolunteerShiftStatus.ACTIVE) return null
        if (row[EventTable.status] == EventStatus.CANCELLED || start.toString() != notice.refSlot) return null
        if (start <= OrganizationTimeZone.wallNow()) return null
        val memberId = notice.memberId ?: return null
        val signedUp =
            !EventVolunteerSignupTable
                .select(EventVolunteerSignupTable.id)
                .where {
                    (EventVolunteerSignupTable.shiftId eq notice.refId) and
                        (EventVolunteerSignupTable.memberId eq memberId) and
                        (EventVolunteerSignupTable.status eq EventVolunteerSignupStatus.CONFIRMED)
                }.empty()
        if (!signedUp) return null
        val member = member(memberId) ?: return null
        val mail =
            mailAddress(member = member, notice = notice)?.let { address ->
                val rendered =
                    NoticeMailTexts.event(
                        language = language(),
                        organization = organizationName(),
                        title = row[EventTable.title],
                        startsAt = start,
                        zone = OrganizationTimeZone.current().id,
                        place = row[EventTable.locationText],
                        link = null,
                        guest = false,
                        shiftDescription = row[EventVolunteerShiftTable.description],
                    )
                PreparedMail(to = address, subject = rendered.subject, body = rendered.body, purpose = SHIFT_REMINDER_PURPOSE)
            }
        return NoticeAction(mail = mail, pushMemberId = memberId, deliverUntil = wallToSystem(start))
    }

    private fun member(memberId: Uuid): ResultRow? =
        MemberTable
            .selectAll()
            .where { MemberTable.id eq memberId }
            .singleOrNull()
            ?.takeIf { it[MemberTable.anonymizedAt] == null }

    /** The verified address of a member who has not switched this category's mail off, otherwise `null`. */
    private fun mailAddress(
        member: ResultRow,
        notice: ClaimedNotice,
    ): String? {
        val email = member[MemberTable.email].trim()
        if (email.isEmpty() || member[MemberTable.emailVerifiedAt] == null) return null
        val enabled =
            NotificationSettings.isEnabled(
                memberId = member[MemberTable.id],
                category = notice.kind.category,
                channel = NotificationChannel.MAIL,
            )
        return email.takeIf { enabled }
    }

    private fun organizationName(): String =
        OrganizationSettingsTable
            .select(OrganizationSettingsTable.name)
            .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
            .singleOrNull()
            ?.get(OrganizationSettingsTable.name)
            .orEmpty()

    private fun link(path: String) = publicBaseUrl().trimEnd('/') + path
}
