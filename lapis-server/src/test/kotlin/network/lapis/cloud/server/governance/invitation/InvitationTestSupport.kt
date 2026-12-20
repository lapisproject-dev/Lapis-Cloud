package network.lapis.cloud.server.governance.invitation

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberInvitationMailConsentTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentSwitch
import network.lapis.cloud.server.governance.session.SessionFixture
import network.lapis.cloud.server.rpc.MeetingInvitationMailService
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.MeetingInvitationDeliveryStatus
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchStatus
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

internal val INVITATION_NOW = LocalDateTime(2030, 1, 10, 12, 0)

/** A committee with a chair, two ordinary members, a member without an address and an outsider, plus a PLANNED Sitzung. */
internal class InvitationScene(
    val f: InvitationFixture,
) {
    val committee = f.fx.newCommittee()
    val chair = f.fx.newMember().also { f.fx.seat(member = it, committee = committee, role = CommitteeRole.CHAIR) }
    val secretary = f.fx.newMember().also { f.fx.seat(member = it, committee = committee, role = CommitteeRole.SECRETARY) }
    val plain = f.fx.newMember().also { f.fx.seat(member = it, committee = committee, role = CommitteeRole.MEMBER) }
    val noAddress = f.fx.newMember().also { f.fx.seat(member = it, committee = committee, role = CommitteeRole.MEMBER) }
    val outsider = f.fx.newMember()
    val meetingId: Uuid = f.fx.newMeeting(committee = committee, chair = chair, agenda = listOf("TOP 1", "TOP 2")).first

    init {
        f.setEmail(member = noAddress, email = "no-address-${noAddress.memberId}")
    }
}

internal class InvitationFixture {
    val fx = SessionFixture()

    fun service(
        who: CurrentMember,
        limiter: FederationInboxRateLimiter = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes),
        durableOutbox: Boolean = true,
    ) = MeetingInvitationMailService(
        memberSource = { who },
        rateLimiter = limiter,
        durableOutbox = { durableOutbox },
        clock = { INVITATION_NOW },
        publicBaseUrl = { "https://lapis.example" },
        language = { "de" },
    )

    /** Switches the mail on. The consent requirement (on by default) is off here; the consent tests switch it on with [requireConsent]. */
    fun switchOn(by: CurrentMember) =
        transaction {
            MeetingInvitationMailSwitch.set(enabled = true, statuteAcknowledged = true, actor = by.memberId, now = INVITATION_NOW)
            InvitationConsentSwitch.setRequired(false)
        }

    fun requireConsent(onlineAccepted: Boolean = false) =
        transaction {
            InvitationConsentSwitch.setRequired(true)
            InvitationConsentSwitch.setOnlineAccepted(onlineAccepted)
        }

    fun switchOff(by: CurrentMember) =
        transaction {
            MeetingInvitationMailSwitch.set(enabled = false, statuteAcknowledged = false, actor = by.memberId, now = INVITATION_NOW)
        }

    fun setEmail(
        member: CurrentMember,
        email: String,
    ) = transaction { MemberTable.update({ MemberTable.id eq member.memberId }) { it[MemberTable.email] = email } }

    fun setMeetingTitle(
        meetingId: Uuid,
        title: String,
    ) = transaction { MeetingTable.update({ MeetingTable.id eq meetingId }) { it[MeetingTable.title] = title } }

    fun dispatchRows(meetingId: Uuid) =
        transaction { MeetingInvitationDispatchTable.selectAll().where { MeetingInvitationDispatchTable.meetingId eq meetingId }.toList() }

    fun deliveries(dispatchId: Uuid): Map<Uuid, MeetingInvitationDeliveryStatus> =
        transaction {
            MeetingInvitationDeliveryTable
                .selectAll()
                .where { MeetingInvitationDeliveryTable.dispatchId eq dispatchId }
                .associate { it[MeetingInvitationDeliveryTable.memberId] to it[MeetingInvitationDeliveryTable.status] }
        }

    fun dispatchStatus(dispatchId: Uuid): MeetingInvitationDispatchStatus =
        transaction {
            MeetingInvitationDispatchTable
                .selectAll()
                .where {
                    MeetingInvitationDispatchTable.id eq dispatchId
                }.single()[MeetingInvitationDispatchTable.status]
        }

    fun audits(
        type: AuditEntityType,
        entityId: Uuid,
    ): List<String> =
        transaction {
            AuditLogEntryTable
                .select(AuditLogEntryTable.afterSnapshot)
                .where { (AuditLogEntryTable.entityType eq type) and (AuditLogEntryTable.entityId eq entityId) }
                .orderBy(AuditLogEntryTable.sequenceNumber)
                .mapNotNull { it[AuditLogEntryTable.afterSnapshot] }
        }

    /** Test-only direct write (the production writer is the switch): mail off, acknowledgement released (it points at a throw-away member). */
    fun resetSwitch() =
        transaction {
            OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                it[meetingInvitationMailEnabled] = false
                it[meetingInvitationStatuteAckAt] = null
                it[meetingInvitationStatuteAckBy] = null
                it[meetingInvitationConsentRequired] = true
                it[meetingInvitationConsentOnlineAccepted] = false
            }
        }

    fun cleanup() {
        resetSwitch()
        transaction {
            val members = fx.memberIds.toList()
            if (members.isNotEmpty()) {
                MemberInvitationMailConsentTable.deleteWhere { MemberInvitationMailConsentTable.memberId inList members }
            }
            val meetings = fx.meetingIds.toList()
            if (meetings.isNotEmpty()) {
                val ids =
                    MeetingInvitationDispatchTable
                        .select(MeetingInvitationDispatchTable.id)
                        .where {
                            MeetingInvitationDispatchTable.meetingId inList
                                meetings
                        }.map { it[MeetingInvitationDispatchTable.id] }
                if (ids.isNotEmpty()) {
                    MeetingInvitationDeliveryTable.deleteWhere { MeetingInvitationDeliveryTable.dispatchId inList ids }
                    MeetingInvitationDispatchTable.deleteWhere { MeetingInvitationDispatchTable.id inList ids }
                }
            }
        }
        fx.cleanup()
    }
}

/** Records every send; the outcome is scripted per address. Remembers whether a transaction was open while it was called (it must never be). */
internal class ScriptedSender(
    var outcome: (String, Int) -> InvitationSendOutcome = { _, _ -> InvitationSendOutcome.ACCEPTED },
) : MeetingInvitationMailSender {
    val calls = mutableListOf<Triple<String, String, String>>()
    var calledInsideTransaction = false

    override fun send(
        to: String,
        subject: String,
        bodyText: String,
    ): InvitationSendOutcome {
        if (TransactionManager.currentOrNull() != null) calledInsideTransaction = true
        calls += Triple(to, subject, bodyText)
        return outcome(to, calls.count { it.first == to })
    }
}
