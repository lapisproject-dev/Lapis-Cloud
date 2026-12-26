package network.lapis.cloud.server.notice

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.EventRegistrationTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.db.generated.EventVolunteerShiftTable
import network.lapis.cloud.server.db.generated.EventVolunteerSignupTable
import network.lapis.cloud.server.db.generated.MeetingRsvpTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.NoticeDeliveryTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.governance.deadline.plusWall
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDeliveryTable
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDispatchTable
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.rpc.CommitteeSeatFixture
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.rpc.RuleCommitteeFixture
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.EventRegistrationStatus
import network.lapis.cloud.shared.domain.EventStatus
import network.lapis.cloud.shared.domain.EventVisibility
import network.lapis.cloud.shared.domain.EventVolunteerShiftStatus
import network.lapis.cloud.shared.domain.EventVolunteerSignupStatus
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingInvitationDeliveryStatus
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchKind
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchStatus
import network.lapis.cloud.shared.domain.MeetingRsvpAnswer
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

private class Reminder(
    val to: String,
    val body: String,
    val purpose: String,
)

/** V1.9.396 -- the reminders of meetings, events and shifts: who gets one, by which channel, and what stops it. */
abstract class AppointmentReminderScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fx = CommitteeSeatFixture()
        val rc = RuleCommitteeFixture(fx)
        val eventIds = mutableListOf<Uuid>()
        val dispatchIds = mutableListOf<Uuid>()
        lateinit var board: Uuid
        lateinit var settingsBefore: ResultRow

        fun settings() =
            transaction {
                OrganizationSettingsTable.selectAll().where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }.single()
            }

        beforeSpec {
            db.activate()
            board = fx.member(role = AccountRole.ADMIN, displayName = "Termin Admin")
            settingsBefore = settings()
            transaction {
                NotificationSwitch.setAppointmentRemindersInTx(
                    enabled = true,
                    actor = CurrentMember(memberId = board, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE),
                    now = DbClock.nowLocalDateTime(),
                )
            }
        }
        beforeTest { db.assertActive() }
        afterSpec {
            transaction {
                NoticeDeliveryTable.deleteAll()
                MeetingRsvpTable.deleteWhere { MeetingRsvpTable.memberId inList fx.memberIds }
                MeetingInvitationDeliveryTable.deleteWhere { MeetingInvitationDeliveryTable.dispatchId inList dispatchIds }
                MeetingInvitationDispatchTable.deleteWhere { MeetingInvitationDispatchTable.id inList dispatchIds }
                val shifts =
                    EventVolunteerShiftTable
                        .selectAll()
                        .where { EventVolunteerShiftTable.eventId inList eventIds }
                        .map { it[EventVolunteerShiftTable.id] }
                EventVolunteerSignupTable.deleteWhere { EventVolunteerSignupTable.shiftId inList shifts }
                EventVolunteerShiftTable.deleteWhere { EventVolunteerShiftTable.id inList shifts }
                EventRegistrationTable.deleteWhere { EventRegistrationTable.eventId inList eventIds }
                EventTable.deleteWhere { EventTable.id inList eventIds }
                OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                    it[appointmentRemindersEnabled] = false
                    it[meetingInvitationMailEnabled] = settingsBefore[meetingInvitationMailEnabled]
                    it[meetingInvitationStatuteAckAt] = settingsBefore[meetingInvitationStatuteAckAt]
                    it[meetingInvitationStatuteAckBy] = settingsBefore[meetingInvitationStatuteAckBy]
                    it[meetingInvitationConsentRequired] = settingsBefore[meetingInvitationConsentRequired]
                }
            }
            rc.cleanUp()
            fx.cleanUp()
            db.deactivate()
        }

        fun now() = DbClock.nowLocalDateTime()

        fun inHours(hours: Int) = OrganizationTimeZone.wallNow().plusWall(hours.hours)

        fun verifiedMember(status: MemberStatus = MemberStatus.ACTIVE): Uuid {
            val id = fx.member(status = status)
            transaction { MemberTable.update({ MemberTable.id eq id }) { it[emailVerifiedAt] = now() } }
            return id
        }

        fun emailOf(member: Uuid) = transaction { MemberTable.selectAll().where { MemberTable.id eq member }.single()[MemberTable.email] }

        fun worker(sent: MutableList<Reminder>) =
            NoticeDeliveryWorker(
                sender =
                    NoticeMailSender { to, _, body, purpose ->
                        sent += Reminder(to = to, body = body, purpose = purpose)
                        NoticeSendOutcome.ACCEPTED
                    },
                votingRightPolicy = VotingRightPolicy.LEGACY,
                publicBaseUrl = { "https://example.org" },
                language = { "de" },
            )

        fun plan() =
            transaction {
                AppointmentReminderPlanner.planInTx(wallNow = OrganizationTimeZone.wallNow(), now = now())
            }

        fun rows(refId: Uuid) = transaction { NoticeDeliveryTable.selectAll().where { NoticeDeliveryTable.refId eq refId }.toList() }

        fun recipients(refId: Uuid) = rows(refId).map { it[NoticeDeliveryTable.memberId] }

        fun statuses(refId: Uuid) = rows(refId).associate { it[NoticeDeliveryTable.memberId] to it[NoticeDeliveryTable.status] }

        /** A meeting in 10 hours whose committee seats exactly [members]. */
        fun meetingWith(vararg members: Uuid): Uuid {
            val committee = fx.committee()
            members.forEach { fx.seat(committee = committee, member = it) }
            return rc.meeting(committee = committee, scheduledAt = inHours(10))
        }

        /** Switches the invitation mail on and records that [member] was sent the invitation of [meeting] at [sentAt]. */
        fun invite(
            meeting: Uuid,
            member: Uuid,
            sentAt: LocalDateTime,
            consentNeeded: Boolean = false,
        ) = transaction {
            OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                it[meetingInvitationMailEnabled] = true
                it[meetingInvitationStatuteAckAt] = now()
                it[meetingInvitationStatuteAckBy] = board
                it[meetingInvitationConsentRequired] = false
            }
            val dispatch = Uuid.random()
            val row = MeetingTable.selectAll().where { MeetingTable.id eq meeting }.single()
            MeetingInvitationDispatchTable.insert {
                it[id] = dispatch
                it[meetingId] = meeting
                it[kind] = MeetingInvitationDispatchKind.UPDATE
                it[status] = MeetingInvitationDispatchStatus.DONE
                it[activeSlot] = null
                it[initialSlot] = null
                it[consentRequired] = consentNeeded
                it[clientRequestId] = Uuid.random()
                it[previewHash] = "h"
                it[subject] = "s"
                it[bodyText] = "b"
                it[snapshotTitle] = "T"
                it[snapshotScheduledAt] = row[MeetingTable.scheduledAt]
                it[snapshotLocation] = null
                it[snapshotFormat] = MeetingFormat.ONLINE
                it[snapshotAgendaHash] = "a"
                it[recipientCount] = 1
                it[skippedNoAddress] = 0
                it[unverifiedCount] = 0
                it[createdBy] = board
                it[createdAt] = now()
            }
            MeetingInvitationDeliveryTable.insert {
                it[id] = Uuid.random()
                it[dispatchId] = dispatch
                it[memberId] = member
                it[status] = MeetingInvitationDeliveryStatus.SENT
                it[MeetingInvitationDeliveryTable.sentAt] = sentAt
            }
            dispatchIds += dispatch
        }

        test("a meeting reminds the active audience, not who declined, and mails only who was invited in time") {
            val invited = verifiedMember()
            val late = verifiedMember()
            val noConsent = verifiedMember()
            val uninvited = verifiedMember()
            val declined = verifiedMember()
            val friend = verifiedMember(status = MemberStatus.FRIEND)
            val meeting = meetingWith(invited, late, noConsent, uninvited, declined, friend)
            transaction {
                MeetingRsvpStore.setInTx(meetingId = meeting, memberId = declined, answer = MeetingRsvpAnswer.NO, now = now())
            }
            val old = now().minusNotice(3.days)
            invite(meeting = meeting, member = invited, sentAt = old)
            invite(meeting = meeting, member = late, sentAt = now())
            // The latest dispatch decides, so every delivery belongs to it.
            transaction {
                val last = dispatchIds.last()
                MeetingInvitationDeliveryTable.update({ MeetingInvitationDeliveryTable.memberId eq invited }) { it[dispatchId] = last }
                MeetingInvitationDeliveryTable.insert {
                    it[id] = Uuid.random()
                    it[dispatchId] = last
                    it[memberId] = noConsent
                    it[status] = MeetingInvitationDeliveryStatus.SENT
                    it[sentAt] = old
                }
            }
            val sent = mutableListOf<Reminder>()
            worker(sent).tick()
            recipients(meeting) shouldContainExactlyInAnyOrder listOf(invited, late, noConsent, uninvited)
            sent.filter { it.purpose == "meeting-reminder" }.map { it.to } shouldContainExactlyInAnyOrder
                listOf(emailOf(invited), emailOf(noConsent))

            // With consent required and none given, nobody is mailed about a moved meeting.
            transaction {
                MeetingInvitationDispatchTable.update({ MeetingInvitationDispatchTable.id eq dispatchIds.last() }) {
                    it[consentRequired] = true
                }
                MeetingTable.update({ MeetingTable.id eq meeting }) { it[scheduledAt] = inHours(12) }
            }
            val again = mutableListOf<Reminder>()
            worker(again).tick()
            again.shouldBeEmpty()
            // A moved meeting is reminded again: one row per start and recipient.
            rows(meeting).size shouldBe 8
            rows(meeting).map { it[NoticeDeliveryTable.refSlot] }.distinct().size shouldBe 2
        }

        test("a refusal after the planning stops the meeting reminder, and so does a move") {
            val member = verifiedMember()
            val other = verifiedMember()
            val meeting = meetingWith(member, other)
            plan()
            transaction {
                MeetingRsvpStore.setInTx(meetingId = meeting, memberId = member, answer = MeetingRsvpAnswer.NO, now = now())
            }
            val resolver =
                NoticeContentResolver(
                    votingRightPolicy = VotingRightPolicy.LEGACY,
                    publicBaseUrl = { "https://example.org" },
                    language = { "de" },
                )

            fun actionFor(who: Uuid) =
                transaction {
                    val row = rows(meeting).single { it[NoticeDeliveryTable.memberId] == who }
                    resolver.resolve(
                        notice =
                            ClaimedNotice(
                                id = row[NoticeDeliveryTable.id],
                                kind = NoticeKind.MEETING_REMINDER,
                                decisionKind = null,
                                refId = meeting,
                                refSlot = row[NoticeDeliveryTable.refSlot],
                                memberId = who,
                                registrationId = null,
                                attempt = 1,
                            ),
                        now = now(),
                    )
                }
            actionFor(member) shouldBe null
            actionFor(other)!!.pushMemberId shouldBe other
            transaction { MeetingTable.update({ MeetingTable.id eq meeting }) { it[scheduledAt] = inHours(20) } }
            actionFor(other) shouldBe null
        }

        fun event(): Uuid {
            val id = Uuid.random()
            val start = inHours(10)
            transaction {
                EventTable.insert {
                    it[EventTable.id] = id
                    it[slug] = "reminder-$id"
                    it[title] = "Sommerfest"
                    it[description] = "x"
                    it[locationText] = "Halle"
                    it[startsAt] = start
                    it[endsAt] = start.plusWall(2.hours)
                    it[feeAmount] = BigDecimal("0.00")
                    it[feeCurrency] = "EUR"
                    it[status] = EventStatus.PUBLISHED
                    it[visibility] = EventVisibility.PUBLIC
                    it[createdAt] = now()
                    it[createdBy] = board
                }
            }
            eventIds += id
            return id
        }

        fun register(
            event: Uuid,
            member: Uuid?,
            confirmedAt: LocalDateTime,
            status: EventRegistrationStatus = EventRegistrationStatus.CONFIRMED,
        ): Uuid {
            val id = Uuid.random()
            transaction {
                EventRegistrationTable.insert {
                    it[EventRegistrationTable.id] = id
                    it[eventId] = event
                    it[memberId] = member
                    it[guestName] = if (member == null) "Gast" else null
                    it[guestEmail] = if (member == null) "guest-$id@example.org" else null
                    it[activeParticipantKey] = id.toString().takeIf { _ -> status == EventRegistrationStatus.CONFIRMED }
                    it[EventRegistrationTable.status] = status
                    it[feeAmount] = BigDecimal("0.00")
                    it[registeredAt] = confirmedAt
                    it[EventRegistrationTable.confirmedAt] = confirmedAt
                }
            }
            return id
        }

        test("an event reminds confirmed registrations of the day before; a guest gets mail only") {
            val member = verifiedMember()
            val lateMember = verifiedMember()
            val cancelled = verifiedMember()
            val event = event()
            val old = now().minusNotice(3.days)
            register(event = event, member = member, confirmedAt = old)
            register(event = event, member = lateMember, confirmedAt = now())
            register(event = event, member = cancelled, confirmedAt = old, status = EventRegistrationStatus.CANCELLED)
            val guest = register(event = event, member = null, confirmedAt = old)
            plan()
            recipients(event) shouldContainExactlyInAnyOrder listOf(member, null)
            val guestRow = rows(event).single { it[NoticeDeliveryTable.eventRegistrationId] == guest }
            val action =
                transaction {
                    NoticeContentResolver(
                        votingRightPolicy = VotingRightPolicy.LEGACY,
                        publicBaseUrl = { "https://example.org" },
                        language = { "de" },
                    ).resolve(
                        notice =
                            ClaimedNotice(
                                id = guestRow[NoticeDeliveryTable.id],
                                kind = NoticeKind.EVENT_REMINDER,
                                decisionKind = null,
                                refId = event,
                                refSlot = guestRow[NoticeDeliveryTable.refSlot],
                                memberId = null,
                                registrationId = guest,
                                attempt = 1,
                            ),
                        now = now(),
                    )
                }!!
            action.pushMemberId shouldBe null
            action.mail!!.to shouldBe "guest-$guest@example.org"
            action.mail.body shouldNotContain "Benachrichtigungen"
            val sent = mutableListOf<Reminder>()
            worker(sent).tick()
            sent.filter { it.purpose == "event-reminder" }.map { it.to } shouldContainExactlyInAnyOrder
                listOf(emailOf(member), "guest-$guest@example.org")
            sent.single { it.to == emailOf(member) }.body shouldContain "/veranstaltung/reminder-$event"
        }

        test("a shift reminds who signed up in time and is still signed up") {
            val member = verifiedMember()
            val lateMember = verifiedMember()
            val leaver = verifiedMember()
            val event = event()
            val shift = Uuid.random()
            val start = inHours(10)

            fun signUp(
                who: Uuid,
                at: LocalDateTime,
            ) = transaction {
                EventVolunteerSignupTable.insert {
                    it[id] = Uuid.random()
                    it[shiftId] = shift
                    it[memberId] = who
                    it[status] = EventVolunteerSignupStatus.CONFIRMED
                    it[signedUpAt] = at
                    it[activeMemberKey] = who.toString()
                }
            }
            transaction {
                EventVolunteerShiftTable.insert {
                    it[id] = shift
                    it[eventId] = event
                    it[description] = "Aufbau"
                    it[startsAt] = start
                    it[endsAt] = start.plusWall(2.hours)
                    it[neededCount] = 3
                    it[status] = EventVolunteerShiftStatus.ACTIVE
                    it[createdAt] = now()
                    it[createdBy] = board
                }
            }
            signUp(who = member, at = now().minusNotice(3.days))
            signUp(who = lateMember, at = now())
            signUp(who = leaver, at = now().minusNotice(3.days))
            plan()
            recipients(shift) shouldContainExactlyInAnyOrder listOf(member, leaver)
            transaction {
                EventVolunteerSignupTable.update({ EventVolunteerSignupTable.memberId eq leaver }) {
                    it[status] = EventVolunteerSignupStatus.CANCELLED
                    it[activeMemberKey] = null
                }
            }
            val sent = mutableListOf<Reminder>()
            worker(sent).tick()
            val mail = sent.single { it.purpose == "shift-reminder" }
            mail.to shouldBe emailOf(member)
            mail.body shouldContain "Schicht: Aufbau"
            statuses(shift)[leaver] shouldBe "SKIPPED"
        }

        test("more than fifty appointments in the window are all planned in one pass") {
            val member = verifiedMember()
            val committee = fx.committee()
            fx.seat(committee = committee, member = member)
            val meetings = (1..55).map { rc.meeting(committee = committee, scheduledAt = inHours(10)) }
            plan()
            meetings.count { recipients(it) == listOf(member) } shouldBe 55
        }
    })
