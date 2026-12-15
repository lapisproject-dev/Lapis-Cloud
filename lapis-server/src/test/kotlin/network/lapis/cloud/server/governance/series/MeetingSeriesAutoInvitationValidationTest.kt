package network.lapis.cloud.server.governance.series

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.rpc.MeetingSeriesService
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingSeriesInput
import network.lapis.cloud.shared.domain.MeetingUpdateInput
import network.lapis.cloud.shared.domain.RecurrenceFrequency
import network.lapis.cloud.shared.domain.RecurrenceRuleInput
import network.lapis.cloud.shared.domain.RecurrenceWeekday
import network.lapis.cloud.shared.rpc.BadRequestException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** V1.9.376 -- the settings of a series (motion deadline, automatic invitation): ranges and cross rules, persistence, the frozen deadline of a Sitzung and its shift. */
class MeetingSeriesAutoInvitationValidationTest :
    FunSpec({
        val f = SeriesFixture()
        val now = LocalDateTime(2026, 12, 1, 12, 0)
        val start = LocalDateTime(2027, 1, 5, 19, 0)

        beforeSpec { DatabaseConfig.connect() }
        afterTest { transaction { MeetingSeriesSwitch.set(false) } }
        afterSpec { f.cleanup() }

        fun service(who: CurrentMember) =
            MeetingSeriesService(
                memberSource = { who },
                rateLimiter = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes),
                clock = { now },
            )

        fun input(committee: Uuid) =
            MeetingSeriesInput(
                committeeId = committee.toString(),
                titleTemplate = "Vorstandssitzung",
                rule = RecurrenceRuleInput(frequency = RecurrenceFrequency.WEEKLY, byWeekdays = setOf(RecurrenceWeekday.TU)),
                dtstart = start,
                leadDays = 14,
                noticeDays = 7,
                reminderDays = 3,
                defaultFormat = MeetingFormat.IN_PERSON,
            )

        class Scene {
            val committee = f.fx.newCommittee()
            val lead = f.fx.newMember().also { f.fx.seat(member = it, committee = committee, role = CommitteeRole.CHAIR) }
        }

        suspend fun refused(
            s: Scene,
            change: MeetingSeriesInput,
        ) = shouldThrow<BadRequestException> { service(s.lead).createMeetingSeries(change) }

        test(
            "the settings are validated: motion deadline 1..90 and not longer than the lead time, buffer 0..14, auto needs a notice period",
        ) {
            transaction { MeetingSeriesSwitch.set(true) }
            val s = Scene()
            val base = input(s.committee)
            refused(s, base.copy(motionDeadlineDays = 0))
            refused(s, base.copy(motionDeadlineDays = 91))
            refused(s, base.copy(motionDeadlineDays = 15)) // lead time is 14
            refused(s, base.copy(autoInvitationBufferDays = -1))
            refused(s, base.copy(autoInvitationBufferDays = 15))
            refused(s, base.copy(autoInvitationEnabled = true, noticeDays = null))
            refused(s, base.copy(autoInvitationEnabled = true, noticeDays = 7, autoInvitationBufferDays = 8)) // 7 + 8 > lead time 14
            // the same rules on an update
            val created = service(s.lead).createMeetingSeries(base)
            f.seriesIds += Uuid.parse(created.id)
            shouldThrow<BadRequestException> {
                service(s.lead).updateMeetingSeries(seriesId = created.id, input = base.copy(motionDeadlineDays = 0))
            }
            shouldThrow<BadRequestException> {
                service(
                    s.lead,
                ).updateMeetingSeries(seriesId = created.id, input = base.copy(autoInvitationEnabled = true, noticeDays = null))
            }
        }

        test("the limits themselves are accepted and persisted, an omitted setting resets it") {
            transaction { MeetingSeriesSwitch.set(true) }
            val s = Scene()
            val full = input(s.committee).copy(motionDeadlineDays = 14, autoInvitationEnabled = true, autoInvitationBufferDays = 7)
            val created = service(s.lead).createMeetingSeries(full)
            f.seriesIds += Uuid.parse(created.id)
            created.motionDeadlineDays shouldBe 14
            created.autoInvitationEnabled shouldBe true
            created.autoInvitationBufferDays shouldBe 7
            service(s.lead).getMeetingSeries(created.id).autoInvitationEnabled shouldBe true
            val reset = service(s.lead).updateMeetingSeries(seriesId = created.id, input = input(s.committee))
            reset.motionDeadlineDays shouldBe null
            reset.autoInvitationEnabled shouldBe false
            reset.autoInvitationBufferDays shouldBe 2
            val other = Scene()
            service(
                other.lead,
            ).createMeetingSeries(input(other.committee).copy(motionDeadlineDays = 1, autoInvitationBufferDays = 0)).also {
                f.seriesIds += Uuid.parse(it.id)
            }
        }

        test(
            "a planned Sitzung freezes the deadline (slot date - days); changing the series later does not touch it, moving the Sitzung shifts it",
        ) {
            transaction { MeetingSeriesSwitch.set(true) }
            val s = Scene()
            val created = service(s.lead).createMeetingSeries(input(s.committee).copy(motionDeadlineDays = 10))
            val seriesId = Uuid.parse(created.id)
            f.seriesIds += seriesId
            MeetingSeriesPlanner.planOne(seriesId = seriesId, systemNow = LocalDateTime(2026, 12, 22, 12, 0))
            val meeting = f.meetingsOf(seriesId).single()

            fun frozen() =
                transaction { MeetingTable.selectAll().where { MeetingTable.id eq meeting.id }.single()[MeetingTable.motionDeadline] }
            frozen() shouldBe LocalDate(2026, 12, 26)
            service(s.lead).updateMeetingSeries(seriesId = created.id, input = input(s.committee).copy(motionDeadlineDays = 3))
            frozen() shouldBe LocalDate(2026, 12, 26)
            val result =
                service(s.lead).updateMeeting(
                    meetingId = meeting.id.toString(),
                    input =
                        MeetingUpdateInput(
                            title = "Verschoben",
                            scheduledAt = LocalDateTime(2027, 1, 12, 19, 0),
                            location = null,
                            format = MeetingFormat.IN_PERSON,
                        ),
                )
            result.meeting.motionDeadline shouldBe LocalDate(2027, 1, 2)
            frozen() shouldBe LocalDate(2027, 1, 2)
            result.meeting.noticeDeadline shouldBe LocalDate(2027, 1, 5)
        }

        test("a series without a motion deadline plants no deadline on its Sitzung") {
            transaction { MeetingSeriesSwitch.set(true) }
            val s = Scene()
            val created = service(s.lead).createMeetingSeries(input(s.committee))
            val seriesId = Uuid.parse(created.id)
            f.seriesIds += seriesId
            MeetingSeriesPlanner.planOne(seriesId = seriesId, systemNow = LocalDateTime(2026, 12, 22, 12, 0))
            val meeting = f.meetingsOf(seriesId).single()
            transaction { MeetingTable.selectAll().where { MeetingTable.id eq meeting.id }.single()[MeetingTable.motionDeadline] } shouldBe
                null
        }
    })
