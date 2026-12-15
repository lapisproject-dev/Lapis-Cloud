package network.lapis.cloud.server.governance.series

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDispatchTable
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchKind
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchStatus
import network.lapis.cloud.shared.domain.MeetingStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/** V1.9.372 -- [MeetingSeriesPoller]: the instance switch, the planning phase and the once-only invitation reminder with its recipient cascade. */
class MeetingSeriesPollerTest :
    FunSpec({
        val f = SeriesFixture()

        beforeSpec { DatabaseConfig.connect() }
        afterTest { transaction { MeetingSeriesSwitch.set(false) } }
        afterSpec { f.cleanup() }

        fun at(
            y: Int,
            m: Int,
            d: Int,
        ) = LocalDateTime(y, m, d, 12, 0)

        fun poller(
            mailer: RecordingReminderMailer,
            now: LocalDateTime,
        ) = MeetingSeriesPoller(config = MeetingSeriesConfig.load { null }, mailer = mailer, clock = { now })

        fun emailOf(id: Uuid) = transaction { MemberTable.selectAll().where { MemberTable.id eq id }.single()[MemberTable.email] }

        fun switch(on: Boolean) = transaction { MeetingSeriesSwitch.set(on) }

        test("the poller never starts by itself: the env switch is off by default") {
            MeetingSeriesConfig.load { null }.pollerEnabled shouldBe false
            MeetingSeriesConfig.load { if (it == "LAPIS_MEETING_SERIES_POLLER_ENABLED") "true" else null }.pollerEnabled shouldBe true
            MeetingSeriesConfig.load { if (it == "LAPIS_MEETING_SERIES_POLL_INTERVAL_SECONDS") "1" else null }.pollIntervalSeconds shouldBe
                60
            MeetingSeriesConfig.load { if (it == "LAPIS_MEETING_SERIES_MAX_PER_TICK") "999999" else null }.maxPerTick shouldBe 5000
        }

        test("with a batch size of one every ACTIVE series is still planned eventually (rotating cursor, no starvation)") {
            val a = f.newSeries(committee = f.fx.newCommittee())
            val b = f.newSeries(committee = f.fx.newCommittee())
            val p =
                MeetingSeriesPoller(
                    config = MeetingSeriesConfig.load { if (it == "LAPIS_MEETING_SERIES_MAX_PER_TICK") "1" else null },
                    mailer = RecordingReminderMailer(),
                    clock = { at(2026, 12, 22) },
                )
            switch(true)
            repeat(100) {
                p.tick()
                if (f.meetingsOf(a).isNotEmpty() && f.meetingsOf(b).isNotEmpty()) return@repeat
            }
            f.meetingsOf(a) shouldHaveSize 1
            f.meetingsOf(b) shouldHaveSize 1
        }

        test("with the instance switch off a pass changes nothing; with it on the Sitzung appears, and a second pass adds none") {
            val series = f.newSeries(committee = f.fx.newCommittee())
            val mailer = RecordingReminderMailer()
            val p = poller(mailer, at(2026, 12, 22))
            switch(false)
            p.tick()
            f.meetingsOf(series) shouldHaveSize 0
            switch(true)
            p.tick()
            p.tick()
            f.meetingsOf(series) shouldHaveSize 1
        }

        test("the reminder goes out exactly once over several passes, after the commit, and is audited without a name") {
            val chair = f.fx.newMember()
            val committee = f.fx.newCommittee()
            val series = f.newSeries(committee = committee, chair = chair)
            switch(true)
            val mailer = RecordingReminderMailer()
            poller(mailer, at(2026, 12, 22)).tick() // creates the Sitzung; deadline 2026-12-29, reminder 3 days before = 2026-12-26
            val own = f.meetingsOf(series).single().id

            fun ownSent() = mailer.sent.filter { it.meetingId == own }
            ownSent() shouldHaveSize 0
            poller(mailer, at(2026, 12, 25)).tick()
            ownSent() shouldHaveSize 0
            repeat(3) { poller(mailer, at(2026, 12, 26)).tick() }
            ownSent() shouldHaveSize 1
            mailer.calledInsideTransaction shouldBe false
            val note = ownSent().single()
            note.recipientEmails shouldBe listOf(emailOf(chair.memberId))
            note.noticeDeadline shouldBe LocalDate(2026, 12, 29)
            val meeting = f.meetingsOf(series).single()
            val audits = f.audits(type = AuditEntityType.MEETING, entityId = meeting.id).filter { it.contains("INVITATION_REMINDER_SENT") }
            audits shouldHaveSize 1
            audits.single().contains(emailOf(chair.memberId)) shouldBe false
        }

        test("an invitation record, a past Sitzung and a cancelled Sitzung get no reminder") {
            val committee = f.fx.newCommittee()
            val chair = f.fx.newMember()
            val series = f.newSeries(committee = committee, chair = chair)
            switch(true)
            val mailer = RecordingReminderMailer()
            poller(mailer, at(2026, 12, 22)).tick()
            val meeting = f.meetingsOf(series).single()
            transaction {
                MeetingTable.update({ MeetingTable.id eq meeting.id }) {
                    it[invitationConfirmedAt] = LocalDateTime(2026, 12, 23, 10, 0)
                    it[invitationConfirmedBy] = chair.memberId
                }
            }
            poller(mailer, at(2026, 12, 27)).tick()
            mailer.sent.filter { it.meetingId == meeting.id } shouldHaveSize 0
            transaction {
                MeetingTable.update({ MeetingTable.id eq meeting.id }) {
                    it[invitationConfirmedAt] = null
                    it[invitationConfirmedBy] = null
                }
            }
            f.setMeetingStatus(meetingId = meeting.id, status = MeetingStatus.CANCELLED)
            poller(mailer, at(2026, 12, 27)).tick()
            mailer.sent.filter { it.meetingId == meeting.id } shouldHaveSize 0
            f.setMeetingStatus(meetingId = meeting.id, status = MeetingStatus.PLANNED)
            poller(mailer, at(2027, 1, 6)).tick() // the Sitzung (2027-01-05) lies in the past
            mailer.sent.filter { it.meetingId == meeting.id } shouldHaveSize 0
        }

        test("the reminder skips a Sitzung that already has a dispatch of any kind (V1.9.376)") {
            val chair = f.fx.newMember()
            val series = f.newSeries(committee = f.fx.newCommittee(), chair = chair)
            switch(true)
            val mailer = RecordingReminderMailer()
            poller(mailer, at(2026, 12, 22)).tick()
            val own = f.meetingsOf(series).single().id
            val dispatchId = Uuid.random()
            transaction {
                MeetingInvitationDispatchTable.insert {
                    it[id] = dispatchId
                    it[meetingId] = own
                    it[kind] = MeetingInvitationDispatchKind.UPDATE
                    it[status] = MeetingInvitationDispatchStatus.DONE
                    it[activeSlot] = null
                    it[initialSlot] = null
                    it[clientRequestId] = Uuid.random()
                    it[previewHash] = "h"
                    it[subject] = "s"
                    it[bodyText] = "b"
                    it[snapshotTitle] = "T"
                    it[snapshotScheduledAt] = LocalDateTime(2027, 1, 5, 19, 0)
                    it[snapshotLocation] = null
                    it[snapshotFormat] = MeetingFormat.ONLINE
                    it[snapshotAgendaHash] = "a"
                    it[recipientCount] = 1
                    it[skippedNoAddress] = 0
                    it[unverifiedCount] = 0
                    it[createdBy] = chair.memberId
                    it[createdAt] = LocalDateTime(2026, 12, 23, 10, 0)
                }
            }
            try {
                poller(mailer, at(2026, 12, 26)).tick()
                mailer.sent.filter { it.meetingId == own } shouldHaveSize 0
            } finally {
                transaction { MeetingInvitationDispatchTable.deleteWhere { MeetingInvitationDispatchTable.id eq dispatchId } }
            }
            poller(mailer, at(2026, 12, 26)).tick()
            mailer.sent.filter { it.meetingId == own } shouldHaveSize 1
        }

        test("recipient cascade: the leadership of the Sitzung, else the leadership seats, else the BOARD accounts") {
            val board = f.fx.newMember(role = AccountRole.BOARD)
            val boardMail = emailOf(board.memberId)

            // (1) leadership of the Sitzung
            val chair = f.fx.newMember()
            val c1 = f.fx.newCommittee()
            val s1 = f.newSeries(committee = c1, chair = chair)
            // (2) leadership seat of the committee
            val seated = f.fx.newMember()
            val c2 = f.fx.newCommittee()
            f.fx.seat(member = seated, committee = c2, role = CommitteeRole.CHAIR)
            val s2 = f.newSeries(committee = c2)
            // (3) nobody -> BOARD
            val c3 = f.fx.newCommittee()
            val s3 = f.newSeries(committee = c3)
            switch(true)
            val mailer = RecordingReminderMailer()
            poller(mailer, at(2026, 12, 22)).tick()
            poller(mailer, at(2026, 12, 26)).tick()

            fun mailFor(series: Uuid) = mailer.sent.single { it.meetingId == f.meetingsOf(series).single().id }.recipientEmails
            mailFor(s1) shouldBe listOf(emailOf(chair.memberId))
            mailFor(s2) shouldBe listOf(emailOf(seated.memberId))
            mailFor(s3) shouldContain boardMail
        }
    })
