package network.lapis.cloud.server.governance.session

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.conference.ConferenceAudioGrantState
import network.lapis.cloud.server.conference.ConferenceNotesState
import network.lapis.cloud.server.conference.ConferenceWhiteboardState
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.events.EVENT_ONLINE_CONFIG
import network.lapis.cloud.server.events.EventFakeLiveKit
import network.lapis.cloud.server.events.EventOnlineServices
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.rpc.GovernanceService
import network.lapis.cloud.server.rpc.ProtocolDraftService
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MeetingStatus
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * V1.9.387 -- the two preparation-note methods of `IProtocolDraftService` reach the operations through `ProtocolDraftService`, a caller without
 * a session is refused, `getMeetingDetail` tells only the chair and the minute taker that notes exist as a feature, and removing an agenda item
 * (the route of the board, the recording office and an administrator) silently takes its note with it.
 */
class MeetingPreparationNoteServiceTest :
    FunSpec({
        val fx = SessionFixture()
        val connected = FakeConnectedMembers()
        val enabled =
            EventOnlineServices.create(
                config = EVENT_ONLINE_CONFIG,
                liveKitAdminClient = EventFakeLiveKit(),
                whiteboardState = ConferenceWhiteboardState(),
                notesState = ConferenceNotesState(),
                audioGrantState = ConferenceAudioGrantState(),
                memberJoinRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
                adminRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
            )

        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        afterSpec { fx.cleanup() }

        fun withService(block: suspend (suspend (actor: Uuid?, name: String, params: String) -> String) -> Unit) =
            testApplication {
                application {
                    install(StatusPages) { exception<Throwable> { call, cause -> call.respondText("ERR:${cause::class.simpleName}") } }
                    routing {
                        post("/op/{name}") {
                            val service = ProtocolDraftService(call = call, noteOperations = fx.noteOps())
                            val gs = GovernanceService(call = call, eventOnline = enabled, connectedMembers = connected)
                            val q = call.request.queryParameters
                            val out: String =
                                when (call.parameters["name"]) {
                                    "list" ->
                                        service.listMeetingPreparationNotes(q["m"]!!).let {
                                            "${it.writable}|${it.notes.joinToString { n ->
                                                n.body
                                            }}"
                                        }
                                    "save" ->
                                        service
                                            .saveMeetingPreparationNote(
                                                meetingId = q["m"]!!,
                                                agendaItemId = q["i"]!!,
                                                expectedVersion = q["v"]!!.toLong(),
                                                body = q["b"]!!,
                                            ).let { "${it.saved}|${it.version}" }
                                    "detail" -> gs.getMeetingDetail(q["m"]!!).canUsePreparationNotes.toString()
                                    "removeAgenda" -> {
                                        gs.removeAgendaItem(q["id"]!!)
                                        "ok"
                                    }
                                    else -> error("unknown op")
                                }
                            call.respondText(out)
                        }
                    }
                }
                block { actor, name, params ->
                    client.post("/op/$name?$params") { if (actor != null) header("X-Member-Id", actor.toString()) }.bodyAsText()
                }
            }

        test("both methods reach the operations; no session is refused; a stranger and an administrator get a not-found") {
            val s = fx.scene()
            val m = "m=${s.meetingId}"
            val item = s.agenda[0]
            val admin = fx.newMember(name = "MSX Admin Svc", role = AccountRole.ADMIN)
            val stranger = fx.newMember()
            withService { call ->
                call(s.lead.memberId, "save", "$m&i=$item&v=0&b=Hallo") shouldBe "true|1"
                call(s.minutes.memberId, "list", m) shouldBe "true|Hallo"
                call(null, "list", m) shouldBe "ERR:UnauthenticatedException"
                call(null, "save", "$m&i=$item&v=1&b=x") shouldBe "ERR:UnauthenticatedException"
                listOf(stranger.memberId, admin.memberId, s.participant.memberId).forEach { who ->
                    call(who, "list", m) shouldBe "ERR:NotFoundException"
                    call(who, "save", "$m&i=$item&v=1&b=x") shouldBe "ERR:NotFoundException"
                }
                call(s.lead.memberId, "list", m) shouldBe "true|Hallo"
            }
        }

        test("getMeetingDetail: canUsePreparationNotes is true only for the chair and the minute taker, with or without a note") {
            val s = fx.scene()
            val admin = fx.newMember(name = "MSX Admin Svc2", role = AccountRole.ADMIN)
            withService { call ->
                val m = "m=${s.meetingId}"
                listOf(s.lead to "true", s.minutes to "true", s.participant to "false", admin to "false").forEach { (who, expected) ->
                    call(who.memberId, "detail", m) shouldBe expected
                }
                call(s.lead.memberId, "save", "$m&i=${s.agenda[0]}&v=0&b=da") shouldBe "true|1"
                listOf(s.lead to "true", s.minutes to "true", s.participant to "false", admin to "false").forEach { (who, expected) ->
                    call(who.memberId, "detail", m) shouldBe expected
                }
            }
        }

        test(
            "removeAgendaItem takes the note with the item without a conflict, and the removing administrator never learns that it existed",
        ) {
            val s = fx.scene()
            val admin = fx.newMember(name = "MSX Admin Svc3", role = AccountRole.ADMIN)
            fx.noteOps().write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "weg damit").saved shouldBe true
            fx.noteOps().write(s = s, who = s.lead, itemIndex = 1, expectedVersion = 0, body = "bleibt").saved shouldBe true
            withService { call ->
                call(admin.memberId, "removeAgenda", "id=${s.agenda[0]}") shouldBe "ok"
            }
            noteRowCount(s.meetingId) shouldBe 1
            fx
                .noteOps()
                .list(current = s.lead, meetingId = s.meetingId.toString())
                .notes
                .single()
                .body shouldBe "bleibt"
        }

        test("a cancelled approval item takes its note with it (onMeetingCancelled)") {
            val storage = newStorageRoot()
            try {
                val s = fx.scene()
                val f = fx.finalOps(storage)
                val (target, _) = fx.newMeeting(committee = s.committee, chair = s.lead, minuteTaker = s.minutes, agenda = listOf("Z"))
                reschedule(meetingId = target, at = LocalDateTime(2031, 3, 1, 19, 0))
                s.openAndWrite(final = f)
                val v = s.finaliseAs(final = f, who = s.lead).version!!
                f.confirm(current = s.minutes, meetingId = s.meetingId.toString(), versionId = v.versionId)
                val approvalItem = approvalItemsOf(target).single().first
                fx
                    .noteOps()
                    .save(
                        current = s.lead,
                        meetingId = target.toString(),
                        agendaItemId = approvalItem.toString(),
                        expectedVersion = 0,
                        body = "Notiz am Genehmigungspunkt",
                    ).saved shouldBe true
                fx.setStatus(meetingId = target, status = MeetingStatus.CANCELLED)
                org.jetbrains.exposed.v1.jdbc.transactions.transaction {
                    ProtocolApprovalItems.onMeetingCancelled(target)
                }
                approvalItemsOf(target).size shouldBe 0
                noteRowCount(target) shouldBe 0
            } finally {
                storage.deleteRecursively()
            }
        }
    })
