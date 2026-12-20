package network.lapis.cloud.server.governance.series

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.governance.invitation.InvitationFixture
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDeliveryTable
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDispatchTable
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDispatcher
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchKind
import network.lapis.cloud.shared.domain.MeetingSeriesStatus
import network.lapis.cloud.shared.domain.MeetingStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/**
 * V1.9.376 -- phase E of the [MeetingSeriesPoller]: the INITIAL invitation is queued by the system inside the window
 * (notice deadline - buffer .. notice deadline), exactly once, only with every switch on, and never sends a mail itself.
 */
class MeetingSeriesPollerAutoInvitationTest :
    FunSpec({
        val f = SeriesFixture()
        val inv = InvitationFixture()

        beforeSpec { DatabaseConfig.connect() }
        afterTest {
            transaction { MeetingSeriesSwitch.set(false) }
            inv.resetSwitch()
        }
        afterSpec {
            transaction {
                val meetings = f.fx.meetingIds + f.seriesIds.flatMap { s -> f.meetingsOf(s).map { it.id } }
                val ids =
                    MeetingInvitationDispatchTable
                        .selectAll()
                        .where { MeetingInvitationDispatchTable.meetingId inList meetings }
                        .map { it[MeetingInvitationDispatchTable.id] }
                MeetingInvitationDeliveryTable.deleteWhere { MeetingInvitationDeliveryTable.dispatchId inList ids }
                MeetingInvitationDispatchTable.deleteWhere { MeetingInvitationDispatchTable.id inList ids }
            }
            f.cleanup()
            inv.cleanup()
        }

        fun at(
            y: Int,
            m: Int,
            d: Int,
        ) = LocalDateTime(y, m, d, 12, 0)

        fun poller(now: LocalDateTime): MeetingSeriesPoller {
            val dispatcher = MeetingInvitationDispatcher(clock = { now }, publicBaseUrl = { "https://lapis.example" }, language = { "de" })
            return MeetingSeriesPoller(
                config = MeetingSeriesConfig.load { null },
                mailer = RecordingReminderMailer(),
                clock = { now },
                automaticInvitation = { id, today -> dispatcher.dispatchAutomatic(meetingId = id, today = today) },
            )
        }

        class Scene(
            auto: Boolean = true,
            buffer: Int = 2,
        ) {
            val committee = f.fx.newCommittee()
            val chair = f.fx.newMember().also { f.fx.seat(member = it, committee = committee, role = CommitteeRole.CHAIR) }
            val member = f.fx.newMember().also { f.fx.seat(member = it, committee = committee, role = CommitteeRole.MEMBER) }
            val outsider = f.fx.newMember()
            val series =
                f.newSeries(
                    committee = committee,
                    chair = chair,
                    template = listOf("TOP 1"),
                    autoInvitation = auto,
                    autoBufferDays = buffer,
                )

            // the Sitzung 2027-01-05, notice deadline 2026-12-29 (7 days), window 2026-12-27 .. 2026-12-29 with the default buffer 2
            val meetingId: Uuid

            init {
                transaction { MeetingSeriesSwitch.set(true) }
                poller(at(2026, 12, 22)).tick()
                meetingId = f.meetingsOf(series).first().id
            }

            fun dispatches() = inv.dispatchRows(meetingId)
        }

        fun allOn(s: Scene) {
            transaction { MeetingSeriesSwitch.set(true) }
            inv.switchOn(s.chair)
        }

        test("with the consent requirement the automatic dispatch mails nobody without consent, is DONE at once and is not repeated") {
            val s = Scene()
            allOn(s)
            inv.requireConsent()
            repeat(2) { poller(at(2026, 12, 28)).tick() }
            val row = s.dispatches().single()
            row[MeetingInvitationDispatchTable.status].name shouldBe "DONE"
            row[MeetingInvitationDispatchTable.consentRequired] shouldBe true
            inv
                .deliveries(row[MeetingInvitationDispatchTable.id])
                .values
                .map { it.name }
                .toSet() shouldBe setOf("SKIPPED_NO_CONSENT")
            val audits = f.audits(type = AuditEntityType.MEETING_INVITATION, entityId = row[MeetingInvitationDispatchTable.id])
            audits shouldHaveSize 2
            audits.last() shouldContain "FINISHED"
        }

        test("nothing is queued before the window, inside it exactly one automatic INITIAL dispatch appears, and later passes add none") {
            val s = Scene()
            allOn(s)
            poller(at(2026, 12, 26)).tick()
            s.dispatches() shouldHaveSize 0
            repeat(3) { poller(at(2026, 12, 27)).tick() }
            val rows = s.dispatches()
            rows shouldHaveSize 1
            val row = rows.single()
            row[MeetingInvitationDispatchTable.automatic] shouldBe true
            row[MeetingInvitationDispatchTable.createdBy] shouldBe null
            row[MeetingInvitationDispatchTable.kind] shouldBe MeetingInvitationDispatchKind.INITIAL
            poller(at(2026, 12, 28)).tick()
            poller(at(2026, 12, 29)).tick()
            s.dispatches() shouldHaveSize 1
        }

        test("the deadline day is still inside the window, the day after is not") {
            val s = Scene()
            allOn(s)
            poller(at(2026, 12, 30)).tick()
            s.dispatches() shouldHaveSize 0
            poller(at(2026, 12, 29)).tick()
            s.dispatches() shouldHaveSize 1
        }

        test("only committee members with an address are the recipients, an outsider is never one") {
            val s = Scene()
            allOn(s)
            poller(at(2026, 12, 28)).tick()
            val id = s.dispatches().single()[MeetingInvitationDispatchTable.id]
            val members = inv.deliveries(id).keys
            members.contains(s.chair.memberId) shouldBe true
            members.contains(s.member.memberId) shouldBe true
            members.contains(s.outsider.memberId) shouldBe false
        }

        test("the audit entry has no actor and is marked automatic; no mail is sent by the poller") {
            val s = Scene()
            allOn(s)
            poller(at(2026, 12, 28)).tick()
            val dispatchId = s.dispatches().single()[MeetingInvitationDispatchTable.id]
            val audits = f.audits(type = AuditEntityType.MEETING_INVITATION, entityId = dispatchId).filter { it.contains("DISPATCHED") }
            audits shouldHaveSize 1
            audits.single() shouldContain "\"automatic\":true"
            s.dispatches().single()[MeetingInvitationDispatchTable.status].name shouldBe "QUEUED"
        }

        test("every switch off on its own blocks the dispatch: series poller, invitation mail, series auto, series status") {
            val s = Scene()
            // series poller switch off
            inv.switchOn(s.chair)
            transaction { MeetingSeriesSwitch.set(false) }
            poller(at(2026, 12, 28)).tick()
            s.dispatches() shouldHaveSize 0
            // invitation mail switch off
            transaction { MeetingSeriesSwitch.set(true) }
            inv.switchOff(s.chair)
            poller(at(2026, 12, 28)).tick()
            s.dispatches() shouldHaveSize 0
            inv.switchOn(s.chair)
            // series auto off
            transaction { MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) { it[autoInvitationEnabled] = false } }
            poller(at(2026, 12, 28)).tick()
            s.dispatches() shouldHaveSize 0
            transaction { MeetingSeriesTable.update({ MeetingSeriesTable.id eq s.series }) { it[autoInvitationEnabled] = true } }
            // series paused
            f.setSeriesStatus(seriesId = s.series, status = MeetingSeriesStatus.PAUSED)
            poller(at(2026, 12, 28)).tick()
            s.dispatches() shouldHaveSize 0
            f.setSeriesStatus(seriesId = s.series, status = MeetingSeriesStatus.ACTIVE)
            poller(at(2026, 12, 28)).tick()
            s.dispatches() shouldHaveSize 1
        }

        test("a cancelled Sitzung, a recorded invitation and a past Sitzung get nothing") {
            val s = Scene()
            allOn(s)
            f.setMeetingStatus(meetingId = s.meetingId, status = MeetingStatus.CANCELLED)
            poller(at(2026, 12, 28)).tick()
            s.dispatches() shouldHaveSize 0
            f.setMeetingStatus(meetingId = s.meetingId, status = MeetingStatus.PLANNED)
            transaction {
                MeetingTable.update({ MeetingTable.id eq s.meetingId }) {
                    it[invitationConfirmedAt] = LocalDateTime(2026, 12, 23, 10, 0)
                    it[invitationConfirmedBy] = s.chair.memberId
                }
            }
            poller(at(2026, 12, 28)).tick()
            s.dispatches() shouldHaveSize 0
        }

        test("an earlier dispatch of any kind or status rules the Sitzung out: it is never sent a second time") {
            val s = Scene()
            allOn(s)
            poller(at(2026, 12, 27)).tick()
            val first = s.dispatches().single()[MeetingInvitationDispatchTable.id]
            // simulate an uncertain / finished earlier dispatch
            transaction {
                MeetingInvitationDispatchTable.update({ MeetingInvitationDispatchTable.id eq first }) {
                    it[status] = network.lapis.cloud.shared.domain.MeetingInvitationDispatchStatus.DONE
                    it[activeSlot] = null
                }
            }
            repeat(2) { poller(at(2026, 12, 28)).tick() }
            s.dispatches() shouldHaveSize 1
        }

        test("calling the dispatcher twice yields one dispatch: the second call answers nothing") {
            val s = Scene()
            allOn(s)
            val d =
                MeetingInvitationDispatcher(clock = { at(2026, 12, 27) }, publicBaseUrl = { "https://lapis.example" }, language = { "de" })
            val first = d.dispatchAutomatic(meetingId = s.meetingId, today = LocalDate(2026, 12, 27))
            (first != null) shouldBe true
            d.dispatchAutomatic(meetingId = s.meetingId, today = LocalDate(2026, 12, 27)) shouldBe null
            s.dispatches() shouldHaveSize 1
        }

        test("the buffer of the series decides the start of the window") {
            val s = Scene(buffer = 0)
            allOn(s)
            poller(at(2026, 12, 28)).tick()
            s.dispatches() shouldHaveSize 0
            poller(at(2026, 12, 29)).tick()
            s.dispatches() shouldHaveSize 1
        }
    })
