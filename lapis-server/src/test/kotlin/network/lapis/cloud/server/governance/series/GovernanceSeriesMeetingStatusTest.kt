package network.lapis.cloud.server.governance.series

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.rpc.GovernanceService
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingInput
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.rpc.ConflictException
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/**
 * V1.9.372 -- [GovernanceService.updateMeetingStatus] / [GovernanceService.createMeeting] around a series: the guard against re-opening a Sitzung that
 * already has a successor, the audit entries (CREATED for a manual Sitzung, STATUS_CHANGED only on a real change).
 */
class GovernanceSeriesMeetingStatusTest :
    FunSpec({
        val f = SeriesFixture()

        beforeSpec { DatabaseConfig.connect() }
        afterTest { transaction { MeetingSeriesSwitch.set(false) } }
        afterSpec { f.cleanup() }

        fun Application.routes() {
            install(StatusPages) {
                exception<ConflictException> { call, cause -> call.respondText(cause.message, status = HttpStatusCode.Conflict) }
            }
            routing {
                get("/t/status/{id}/{status}") {
                    val dto =
                        GovernanceService(call = call).updateMeetingStatus(
                            meetingId = call.parameters["id"]!!,
                            status = MeetingStatus.valueOf(call.parameters["status"]!!),
                        )
                    call.respondText(dto.status.name)
                }
                get("/t/create/{committee}") {
                    val dto =
                        GovernanceService(call = call).createMeeting(
                            MeetingInput(
                                committeeId = call.parameters["committee"]!!,
                                title = "Manuelle Sitzung",
                                scheduledAt = LocalDateTime(2027, 6, 1, 19, 0),
                                location = "Vereinsheim",
                                format = MeetingFormat.IN_PERSON,
                            ),
                        )
                    call.respondText(dto.id)
                }
            }
        }

        fun kinds(meeting: Uuid) =
            f.audits(type = AuditEntityType.MEETING, entityId = meeting).map { Regex("\"kind\":\"(\\w+)\"").find(it)!!.groupValues[1] }

        test("a Sitzung with a successor in its series cannot be set back to PLANNED; one without can, and only a real change is audited") {
            val committee = f.fx.newCommittee()
            val board = f.fx.newMember(role = AccountRole.BOARD)
            val series = f.newSeries(committee = committee)
            MeetingSeriesPlanner.planOne(seriesId = series, systemNow = LocalDateTime(2026, 12, 22, 12, 0))
            val first = f.meetingsOf(series).single().id
            f.setMeetingStatus(meetingId = first, status = MeetingStatus.HELD)
            MeetingSeriesPlanner.planOne(seriesId = series, systemNow = LocalDateTime(2027, 1, 6, 12, 0))
            val second = f.meetingsOf(series).last().id
            (first == second) shouldBe false

            testApplication {
                application { routes() }

                suspend fun HttpClient.status(
                    id: Uuid,
                    to: MeetingStatus,
                ) = get("/t/status/$id/${to.name}") { header("X-Member-Id", board.memberId.toString()) }
                val reopen = client.status(first, MeetingStatus.PLANNED)
                reopen.status shouldBe HttpStatusCode.Conflict
                reopen.bodyAsText() shouldContain "Folgesitzung"
                f.meetingsOf(series).first().status shouldBe MeetingStatus.HELD

                // The last Sitzung of the series has no successor: cancelling and re-planning it is fine.
                client.status(second, MeetingStatus.CANCELLED).status shouldBe HttpStatusCode.OK
                client.status(second, MeetingStatus.PLANNED).status shouldBe HttpStatusCode.OK
                // A redundant call writes no audit entry.
                client.status(second, MeetingStatus.PLANNED).status shouldBe HttpStatusCode.OK
            }
            kinds(second) shouldBe listOf("STATUS_CHANGED", "STATUS_CHANGED")
        }

        test("a manually created Sitzung is audited as CREATED with the MANUAL trigger") {
            val committee = f.fx.newCommittee()
            val board = f.fx.newMember(role = AccountRole.BOARD)
            testApplication {
                application { routes() }
                val response = client.get("/t/create/$committee") { header("X-Member-Id", board.memberId.toString()) }
                response.status shouldBe HttpStatusCode.OK
                val id = Uuid.parse(response.bodyAsText())
                f.fx.meetingIds += id
                kinds(id) shouldBe listOf("CREATED")
                f.audits(type = AuditEntityType.MEETING, entityId = id).single() shouldContain "MANUAL"
            }
        }
    })
