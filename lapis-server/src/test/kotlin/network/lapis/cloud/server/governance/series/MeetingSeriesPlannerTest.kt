package network.lapis.cloud.server.governance.series

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MeetingCreationTrigger
import network.lapis.cloud.shared.domain.MeetingSeriesStatus
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/** V1.9.372 -- [MeetingSeriesPlanner]: lead time, invariant, idempotence, template, defaults, standstill, tampering. */
class MeetingSeriesPlannerTest :
    FunSpec({
        val f = SeriesFixture()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { f.cleanup() }

        // 12:00 UTC is 13:00 / 14:00 in Berlin -- the same calendar day in every instance zone the suite uses
        fun at(
            y: Int,
            m: Int,
            d: Int,
        ) = LocalDateTime(y, m, d, 12, 0)

        test("nothing is created before the lead time, exactly one Sitzung at the lead day") {
            val committee = f.fx.newCommittee()
            val series = f.newSeries(committee = committee, template = listOf("Begrüßung", "Berichte"))
            // slot 2027-01-05, lead 14 days => due from 2026-12-22
            MeetingSeriesPlanner.planOne(seriesId = series, systemNow = at(2026, 12, 21)) shouldBe PlanOutcome.NotDue
            f.meetingsOf(series) shouldHaveSize 0
            val outcome = MeetingSeriesPlanner.planOne(seriesId = series, systemNow = at(2026, 12, 22))
            (outcome is PlanOutcome.Created) shouldBe true
            val meeting = f.meetingsOf(series).single()
            meeting.title shouldBe "Vorstandssitzung – 05.01.2027"
            meeting.trigger shouldBe MeetingCreationTrigger.TURNUS
            meeting.calledBy shouldBe null
            meeting.previous shouldBe null
            meeting.slot shouldBe LocalDateTime(2027, 1, 5, 19, 0)
            meeting.noticeDeadline shouldBe LocalDate(2026, 12, 29)
            meeting.status shouldBe MeetingStatus.PLANNED
            // the template items start at position 2: position 1 is kept free for the approval of the previous Protokoll
            val agenda =
                transaction {
                    AgendaItemTable
                        .selectAll()
                        .where { AgendaItemTable.meetingId eq meeting.id }
                        .orderBy(AgendaItemTable.position to SortOrder.ASC)
                        .map { it[AgendaItemTable.position] to it[AgendaItemTable.title] }
                }
            agenda shouldBe listOf(2 to "Begrüßung", 3 to "Berichte")
            val seriesAudit = f.audits(type = AuditEntityType.MEETING_SERIES, entityId = series)
            seriesAudit shouldHaveSize 1
            seriesAudit.single() shouldContain "MEETING_CREATED_BY_SYSTEM"
            // ids, enums, dates and numbers only -- never the title
            seriesAudit.single() shouldNotContain "Vorstandssitzung"
        }

        test("invariant: while the planned Sitzung is open nothing else is created, however often the planner runs") {
            val committee = f.fx.newCommittee()
            val series = f.newSeries(committee = committee)
            MeetingSeriesPlanner.planOne(seriesId = series, systemNow = at(2026, 12, 22))
            repeat(3) { MeetingSeriesPlanner.planOne(seriesId = series, systemNow = at(2027, 1, 20)) shouldBe PlanOutcome.Skipped }
            f.meetingsOf(series) shouldHaveSize 1
        }

        test("after HELD the next slot follows and points back to its predecessor; a cancelled one is replaced by the next rule slot") {
            val committee = f.fx.newCommittee()
            val series = f.newSeries(committee = committee)
            MeetingSeriesPlanner.planOne(seriesId = series, systemNow = at(2026, 12, 22))
            val first = f.meetingsOf(series).single()
            f.setMeetingStatus(meetingId = first.id, status = MeetingStatus.HELD)
            (MeetingSeriesPlanner.planOne(seriesId = series, systemNow = at(2027, 1, 7)) is PlanOutcome.Created) shouldBe true
            val second = f.meetingsOf(series).last()
            second.slot shouldBe LocalDateTime(2027, 1, 12, 19, 0)
            second.previous shouldBe first.id
            f.setMeetingStatus(meetingId = second.id, status = MeetingStatus.CANCELLED)
            (MeetingSeriesPlanner.planOne(seriesId = series, systemNow = at(2027, 1, 8)) is PlanOutcome.Created) shouldBe true
            f.meetingsOf(series).last().slot shouldBe LocalDateTime(2027, 1, 19, 19, 0)
        }

        test("a paused or ended series and an inactive committee plan nothing; the open Sitzung of an ended series stays") {
            val committee = f.fx.newCommittee()
            val paused = f.newSeries(committee = committee, status = MeetingSeriesStatus.PAUSED)
            MeetingSeriesPlanner.planOne(seriesId = paused, systemNow = at(2026, 12, 30)) shouldBe PlanOutcome.Skipped
            f.setSeriesStatus(seriesId = paused, status = MeetingSeriesStatus.ACTIVE)
            MeetingSeriesPlanner.planOne(seriesId = paused, systemNow = at(2026, 12, 30)).let { (it is PlanOutcome.Created) shouldBe true }
            f.setSeriesStatus(seriesId = paused, status = MeetingSeriesStatus.ENDED)
            MeetingSeriesPlanner.planOne(seriesId = paused, systemNow = at(2027, 2, 1)) shouldBe PlanOutcome.Skipped
            f.meetingsOf(paused).single().status shouldBe MeetingStatus.PLANNED
            val ended = f.newSeries(committee = f.fx.newCommittee(), status = MeetingSeriesStatus.ENDED)
            MeetingSeriesPlanner.planOne(seriesId = ended, systemNow = at(2026, 12, 30)) shouldBe PlanOutcome.Skipped
            val inactive = f.fx.newCommittee()
            val orphan = f.newSeries(committee = inactive)
            transaction {
                CommitteeTable.update({ CommitteeTable.id eq inactive }) { it[active] = false }
            }
            MeetingSeriesPlanner.planOne(seriesId = orphan, systemNow = at(2026, 12, 30)) shouldBe PlanOutcome.Skipped
            f.meetingsOf(orphan) shouldHaveSize 0
        }

        test("the end date stops the series; a standstill of months creates only the next future slot, none in the past") {
            val committee = f.fx.newCommittee()
            val limited = f.newSeries(committee = committee, endsOn = LocalDate(2027, 1, 4))
            MeetingSeriesPlanner.planOne(seriesId = limited, systemNow = at(2026, 12, 30)) shouldBe PlanOutcome.NotDue
            val idle = f.newSeries(committee = f.fx.newCommittee())
            (MeetingSeriesPlanner.planOne(seriesId = idle, systemNow = at(2027, 7, 1)) is PlanOutcome.Created) shouldBe true
            f.meetingsOf(idle).single().slot shouldBe LocalDateTime(2027, 7, 6, 19, 0)
        }

        test("default chair and minute taker are taken over only while they are ACTIVE members") {
            val committee = f.fx.newCommittee()
            val active = f.fx.newMember()
            val gone = f.fx.newMember(status = MemberStatus.WITHDRAWN)
            val series = f.newSeries(committee = committee, chair = active, minuteTaker = gone)
            MeetingSeriesPlanner.planOne(seriesId = series, systemNow = at(2026, 12, 22))
            f.meetingsOf(series).single().chair shouldBe active.memberId
            val other = f.newSeries(committee = f.fx.newCommittee(), chair = gone)
            MeetingSeriesPlanner.planOne(seriesId = other, systemNow = at(2026, 12, 22))
            f.meetingsOf(other).single().chair shouldBe null
            (active.role == AccountRole.MEMBER) shouldBe true
        }

        test("a series with a tampered rule fails alone: the poller pass goes on with the others") {
            val broken = f.newSeries(committee = f.fx.newCommittee(), rrule = "FREQ=WEEKLY;INTERVAL=1;BYDAY=TU;BYHOUR=3")
            val healthy = f.newSeries(committee = f.fx.newCommittee())
            transaction { MeetingSeriesSwitch.set(true) }
            try {
                val poller =
                    MeetingSeriesPoller(
                        config = MeetingSeriesConfig.load { null },
                        mailer = RecordingReminderMailer(),
                        clock = { at(2026, 12, 22) },
                    )
                poller.tick()
                f.meetingsOf(broken) shouldHaveSize 0
                f.meetingsOf(healthy) shouldHaveSize 1
            } finally {
                transaction { MeetingSeriesSwitch.set(false) }
            }
        }
    })
