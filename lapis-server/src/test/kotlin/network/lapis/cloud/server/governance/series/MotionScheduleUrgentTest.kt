package network.lapis.cloud.server.governance.series

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.governance.session.newMotion
import network.lapis.cloud.server.rpc.GovernanceService
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.MotionStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/**
 * V1.9.376 -- scheduling a motion against the motion deadline of a Sitzung: the deadline day still counts, a main motion after it needs an urgent
 * reason (20..1000 characters, trimmed, audited), an amendment is exempt, a regular scheduling clears an earlier reason.
 */
class MotionScheduleUrgentTest :
    FunSpec({
        val f = SeriesFixture()
        val deadline = LocalDate(2030, 6, 10)
        val reason = "Der Mietvertrag läuft aus und muss vor der nächsten Sitzung entschieden werden."

        var nextPosition = 10

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { f.cleanup() }

        class Scene(
            deadlineDay: LocalDate? = deadline,
        ) {
            val committee = f.fx.newCommittee()
            val chair = f.fx.newMember().also { f.fx.seat(member = it, committee = committee, role = CommitteeRole.CHAIR) }
            val plain = f.fx.newMember().also { f.fx.seat(member = it, committee = committee, role = CommitteeRole.MEMBER) }
            val agenda = f.fx.newMeeting(committee = committee, chair = chair, agenda = emptyList())
            val meetingId: Uuid = agenda.first

            init {
                transaction { MeetingTable.update({ MeetingTable.id eq meetingId }) { it[motionDeadline] = deadlineDay } }
            }

            fun motion(
                status: MotionStatus = MotionStatus.REVIEWED,
                amends: Uuid? = null,
            ) = f.fx.newMotion(committee = committee, submitter = plain, status = status, amends = amends)

            fun row(id: Uuid) = transaction { MotionTable.selectAll().where { MotionTable.id eq id }.single() }
        }

        /** Calls the service as [who] with the system clock at [today]; answers "OK:<status>" or the exception class name. */
        fun call(
            who: CurrentMember,
            today: LocalDate,
            motion: Uuid,
            meeting: Uuid,
            urgentReason: String? = null,
        ): String {
            var answer = ""
            testApplication {
                application {
                    routing {
                        post("/s") {
                            val service =
                                GovernanceService(call = call, clock = { LocalDateTime(today.year, today.month, today.day, 12, 0) })
                            answer =
                                try {
                                    val dto =
                                        if (urgentReason == null) {
                                            service.scheduleMotion(
                                                id = motion.toString(),
                                                meetingId = meeting.toString(),
                                                position = nextPosition++,
                                            )
                                        } else {
                                            service.scheduleMotionUrgent(
                                                id = motion.toString(),
                                                meetingId = meeting.toString(),
                                                position = nextPosition++,
                                                reason = urgentReason,
                                            )
                                        }
                                    "OK:${dto.status}"
                                } catch (e: Exception) {
                                    e::class.simpleName ?: "?"
                                }
                            call.respondText(answer)
                        }
                    }
                }
                client.post("/s") { header("X-Member-Id", who.memberId.toString()) }.bodyAsText()
            }
            return answer
        }

        test("before and on the deadline day a regular scheduling works, the day after it is refused with a conflict") {
            val s = Scene()
            call(s.chair, LocalDate(2030, 6, 9), s.motion(), s.meetingId) shouldBe "OK:SCHEDULED"
            call(s.chair, deadline, s.motion(), s.meetingId) shouldBe "OK:SCHEDULED"
            call(s.chair, LocalDate(2030, 6, 11), s.motion(), s.meetingId) shouldBe "ConflictException"
        }

        test("a Sitzung without a motion deadline never refuses, and an urgent scheduling there is a bad request") {
            val s = Scene(deadlineDay = null)
            call(s.chair, LocalDate(2031, 1, 1), s.motion(), s.meetingId) shouldBe "OK:SCHEDULED"
            call(s.chair, LocalDate(2031, 1, 1), s.motion(), s.meetingId, urgentReason = reason) shouldBe "BadRequestException"
        }

        test("urgent after the deadline: stored, audited with the reason and the deadline, status SCHEDULED") {
            val s = Scene()
            val m = s.motion()
            call(s.chair, LocalDate(2030, 6, 12), m, s.meetingId, urgentReason = reason) shouldBe "OK:SCHEDULED"
            s.row(m)[MotionTable.scheduledUrgentReason] shouldBe reason
            val audits = f.audits(type = AuditEntityType.MEETING, entityId = s.meetingId).filter { it.contains("MOTION_SCHEDULED_URGENT") }
            audits.size shouldBe 1
            audits.single() shouldContain reason
            audits.single() shouldContain m.toString()
            audits.single() shouldContain "2030-06-10"
        }

        test("the reason must be 20 to 1000 characters after trimming, and it is stored trimmed") {
            val s = Scene()
            val late = LocalDate(2030, 6, 12)
            call(s.chair, late, s.motion(), s.meetingId, urgentReason = "x".repeat(19)) shouldBe "BadRequestException"
            call(s.chair, late, s.motion(), s.meetingId, urgentReason = "   " + "x".repeat(19) + "   ") shouldBe "BadRequestException"
            call(s.chair, late, s.motion(), s.meetingId, urgentReason = "x".repeat(1001)) shouldBe "BadRequestException"
            call(s.chair, late, s.motion(), s.meetingId, urgentReason = "") shouldBe "BadRequestException"
            call(s.chair, late, s.motion(), s.meetingId, urgentReason = "x".repeat(1000)) shouldBe "OK:SCHEDULED"
            val m = s.motion()
            call(s.chair, late, m, s.meetingId, urgentReason = "  " + "y".repeat(20) + "  ") shouldBe "OK:SCHEDULED"
            s.row(m)[MotionTable.scheduledUrgentReason] shouldBe "y".repeat(20)
        }

        test("an urgent scheduling while the deadline is still open is refused, and nothing is written") {
            val s = Scene()
            val m = s.motion()
            call(s.chair, deadline, m, s.meetingId, urgentReason = reason) shouldBe "BadRequestException"
            s.row(m)[MotionTable.status] shouldBe MotionStatus.REVIEWED
            s.row(m)[MotionTable.scheduledUrgentReason] shouldBe null
        }

        test("an amendment is exempt from the deadline, and cannot be scheduled as urgent") {
            val s = Scene()
            val late = LocalDate(2030, 6, 12)
            val main = s.motion()
            call(s.chair, deadline, main, s.meetingId) shouldBe "OK:SCHEDULED"
            val amendment = s.motion(amends = main)
            call(s.chair, late, amendment, s.meetingId, urgentReason = reason) shouldBe "BadRequestException"
            call(s.chair, late, amendment, s.meetingId) shouldBe "OK:SCHEDULED"
        }

        test("rights: a plain member of the committee may not schedule urgently, a stranger gets the same refusal") {
            val s = Scene()
            val m = s.motion()
            val stranger = f.fx.newMember()
            call(s.plain, LocalDate(2030, 6, 12), m, s.meetingId, urgentReason = reason) shouldBe "ForbiddenException"
            call(stranger, LocalDate(2030, 6, 12), m, s.meetingId, urgentReason = reason) shouldBe "ForbiddenException"
            s.row(m)[MotionTable.status] shouldBe MotionStatus.REVIEWED
        }

        test("a regular scheduling clears the reason of an earlier urgent one") {
            val s = Scene()
            val m = s.motion()
            call(s.chair, LocalDate(2030, 6, 12), m, s.meetingId, urgentReason = reason) shouldBe "OK:SCHEDULED"
            transaction { MotionTable.update({ MotionTable.id eq m }) { it[status] = MotionStatus.POSTPONED } }
            // a Sitzung of the same committee without a deadline
            val next = f.fx.newMeeting(committee = s.committee, chair = s.chair).first
            call(s.chair, LocalDate(2030, 6, 12), m, next) shouldBe "OK:SCHEDULED"
            s.row(m)[MotionTable.scheduledUrgentReason] shouldBe null
        }
    })
