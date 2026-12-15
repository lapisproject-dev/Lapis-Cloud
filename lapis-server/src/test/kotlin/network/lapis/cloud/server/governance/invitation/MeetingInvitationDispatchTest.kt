package network.lapis.cloud.server.governance.invitation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MeetingCreationTrigger
import network.lapis.cloud.shared.domain.MeetingInvitationDeliveryStatus
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchInput
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchKind
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchStatus
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

/** V1.9.374 -- preview and dispatch: switch, rights, frozen audience, idempotency by client request id, the race of two concurrent dispatches. */
class MeetingInvitationDispatchTest :
    FunSpec({
        val f = InvitationFixture()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec {
            f.cleanup()
        }

        fun input(
            scene: InvitationScene,
            hash: String,
            requestId: Uuid = Uuid.random(),
        ) = MeetingInvitationDispatchInput(
            meetingId = scene.meetingId.toString(),
            clientRequestId = requestId.toString(),
            previewHash = hash,
        )

        fun on(scene: InvitationScene) = f.switchOn(scene.chair)

        test("everything is refused while the instance switch is off") {
            val s = InvitationScene(f)
            f.switchOff(s.chair)
            shouldThrow<ConflictException> { runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) } }
                .message shouldContain "ausgeschaltet"
        }

        test("rights: the chair previews and dispatches, a secretary may not, everybody else gets the uniform 'not found'") {
            val s = InvitationScene(f)
            on(s)
            val preview = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            preview.kind shouldBe MeetingInvitationDispatchKind.INITIAL
            shouldThrow<ForbiddenException> {
                runBlocking {
                    f
                        .service(
                            who = s.secretary,
                        ).previewMeetingInvitation(s.meetingId.toString())
                }
            }
            val unknown =
                shouldThrow<NotFoundException> {
                    runBlocking {
                        f
                            .service(
                                who = s.outsider,
                            ).previewMeetingInvitation(Uuid.random().toString())
                    }
                }
            val foreign =
                shouldThrow<NotFoundException> {
                    runBlocking {
                        f
                            .service(
                                who = s.outsider,
                            ).previewMeetingInvitation(s.meetingId.toString())
                    }
                }
            foreign.message shouldBe unknown.message
            shouldThrow<NotFoundException> { runBlocking { f.service(who = s.outsider).previewMeetingInvitation("not-a-uuid") } }
            shouldThrow<NotFoundException> {
                runBlocking { f.service(who = s.outsider).dispatchMeetingInvitation(input(s, preview.previewHash)) }
            }
        }

        test("preview counts the audience: members with an address, members without one are listed as skipped") {
            val s = InvitationScene(f)
            on(s)
            val p = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            p.recipientCount shouldBe 3 // chair, secretary, plain
            p.skippedNoAddress shouldBe 1
            p.subject shouldContain "Einladung"
            p.bodyText shouldContain "TOP 1"
            p.bodyText shouldContain "https://lapis.example/app#/meetings/${s.meetingId}"
        }

        test(
            "a repeat Sitzung with a lowered quorum is not invited before the notice is confirmed; the mail carries the note and the snapshot",
        ) {
            val s = InvitationScene(f)
            on(s)

            fun setRelief(confirmed: Boolean) =
                transaction {
                    MeetingTable.update({ MeetingTable.id eq s.meetingId }) {
                        it[replacesMeetingId] = Uuid.random()
                        it[trigger] = MeetingCreationTrigger.QUORUM_FAILED
                        it[quorumRelief] = true
                        it[quorumReliefNoticeConfirmedAt] = if (confirmed) INVITATION_NOW else null
                    }
                }
            setRelief(confirmed = false)
            shouldThrow<ConflictException> { runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) } }
                .message shouldContain "abgesenkten Beschlussfähigkeit"
            shouldThrow<ConflictException> {
                runBlocking { f.service(who = s.chair).dispatchMeetingInvitation(input(s, "x".repeat(64))) }
            }
            setRelief(confirmed = true)
            val p = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            p.bodyText shouldContain "nicht beschlussfähigen Sitzung"
            runBlocking { f.service(who = s.chair).dispatchMeetingInvitation(input(s, p.previewHash)) }
            val snapshot =
                transaction {
                    MeetingInvitationDispatchTable
                        .select(MeetingInvitationDispatchTable.snapshotQuorumRelief)
                        .where { MeetingInvitationDispatchTable.meetingId eq s.meetingId }
                        .map { it[MeetingInvitationDispatchTable.snapshotQuorumRelief] }
                }
            snapshot shouldBe listOf(true)
        }

        test("dispatch freezes audience and text, creates one delivery per member and audits without any text") {
            val s = InvitationScene(f)
            on(s)
            val p = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            val d = runBlocking { f.service(who = s.chair).dispatchMeetingInvitation(input(s, p.previewHash)) }
            d.status shouldBe MeetingInvitationDispatchStatus.QUEUED
            d.kind shouldBe MeetingInvitationDispatchKind.INITIAL
            d.recipientCount shouldBe 3
            d.skippedNoAddress shouldBe 1
            d.pendingCount shouldBe 3
            val deliveries = f.deliveries(Uuid.parse(d.id))
            deliveries.getValue(s.noAddress.memberId) shouldBe MeetingInvitationDeliveryStatus.SKIPPED_NO_ADDRESS
            deliveries.getValue(s.plain.memberId) shouldBe MeetingInvitationDeliveryStatus.PENDING
            deliveries.keys.contains(s.outsider.memberId) shouldBe false
            val audit = f.audits(type = AuditEntityType.MEETING_INVITATION, entityId = Uuid.parse(d.id))
            audit shouldHaveSize 1
            audit.single() shouldContain "DISPATCHED"
            audit.single() shouldNotContain "MSX Sitzung"
            audit.single() shouldNotContain "@"
            runBlocking { f.service(who = s.chair).listMeetingInvitationDispatches(s.meetingId.toString()) }.map { it.id } shouldContain
                d.id
        }

        test("a stale preview is refused: the text or the audience changed since the preview") {
            val s = InvitationScene(f)
            on(s)
            val p = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            f.setMeetingTitle(meetingId = s.meetingId, title = "Geänderter Titel")
            shouldThrow<ConflictException> { runBlocking { f.service(who = s.chair).dispatchMeetingInvitation(input(s, p.previewHash)) } }
                .message shouldContain "veraltet"
            f.dispatchRows(s.meetingId) shouldHaveSize 0
            shouldThrow<BadRequestException> { runBlocking { f.service(who = s.chair).dispatchMeetingInvitation(input(s, "short")) } }
        }

        test(
            "idempotency: the same client request id returns the same dispatch and mails nothing twice, even after the first one finished",
        ) {
            val s = InvitationScene(f)
            on(s)
            val p = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            val requestId = Uuid.random()
            val first = runBlocking { f.service(who = s.chair).dispatchMeetingInvitation(input(s, p.previewHash, requestId)) }
            val again = runBlocking { f.service(who = s.chair).dispatchMeetingInvitation(input(s, p.previewHash, requestId)) }
            again.id shouldBe first.id
            f.dispatchRows(s.meetingId) shouldHaveSize 1
            f.deliveries(Uuid.parse(first.id)).size shouldBe 4
            // another person must not replay the same id
            val admin = f.fx.newMember(role = network.lapis.cloud.shared.domain.AccountRole.ADMIN)
            shouldThrow<ConflictException> {
                runBlocking { f.service(who = admin).dispatchMeetingInvitation(input(s, p.previewHash, requestId)) }
            }
        }

        test("a second dispatch while one is active is refused; after it finished only an UPDATE with a real change is possible") {
            val s = InvitationScene(f)
            on(s)
            val p = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            val first = runBlocking { f.service(who = s.chair).dispatchMeetingInvitation(input(s, p.previewHash)) }
            val second = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            shouldThrow<ConflictException> {
                runBlocking {
                    f
                        .service(
                            who = s.chair,
                        ).dispatchMeetingInvitation(input(s, second.previewHash))
                }
            }.message shouldContain "läuft bereits"
            // let the worker settle the first dispatch
            MeetingInvitationMailWorker(
                config =
                    MeetingInvitationMailConfig.load {
                        null
                    },
                sender = ScriptedSender(),
                clock = { INVITATION_NOW },
            ).tick()
            f.dispatchStatus(Uuid.parse(first.id)) shouldBe MeetingInvitationDispatchStatus.DONE
            // nothing changed -> UPDATE is refused
            val unchanged = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            unchanged.kind shouldBe MeetingInvitationDispatchKind.UPDATE
            unchanged.changedFields shouldBe emptyList()
            shouldThrow<ConflictException> {
                runBlocking {
                    f
                        .service(
                            who = s.chair,
                        ).dispatchMeetingInvitation(input(s, unchanged.previewHash))
                }
            }.message shouldContain "nichts geändert"
            f.setMeetingTitle(meetingId = s.meetingId, title = "Neuer Titel")
            val update = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            update.changedFields shouldBe listOf("TITLE")
            update.subject shouldContain "Änderung"
            val u = runBlocking { f.service(who = s.chair).dispatchMeetingInvitation(input(s, update.previewHash)) }
            u.kind shouldBe MeetingInvitationDispatchKind.UPDATE
            f.dispatchRows(s.meetingId) shouldHaveSize 2
        }

        test("only a planned Sitzung can be invited to") {
            val s = InvitationScene(f)
            on(s)
            val p = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            f.fx.setStatus(meetingId = s.meetingId, status = MeetingStatus.CANCELLED)
            shouldThrow<ConflictException> { runBlocking { f.service(who = s.chair).dispatchMeetingInvitation(input(s, p.previewHash)) } }
                .message shouldContain "angesetzte"
        }

        test("race: two concurrent dispatches with different request ids -> exactly one wins, one dispatch row") {
            val s = InvitationScene(f)
            on(s)
            val p = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            val results = raceTwo { id -> runBlocking { f.service(who = s.chair).dispatchMeetingInvitation(input(s, p.previewHash, id)) } }
            results.count { it.isSuccess } shouldBe 1
            results.single { it.isFailure }.exceptionOrNull().shouldBeInstanceOfConflict()
            f.dispatchRows(s.meetingId) shouldHaveSize 1
        }

        test("race: two concurrent dispatches with the SAME request id -> both answer with the one dispatch") {
            val s = InvitationScene(f)
            on(s)
            val p = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            val shared = Uuid.random()
            val results =
                raceTwo { _ ->
                    runBlocking { f.service(who = s.chair).dispatchMeetingInvitation(input(s, p.previewHash, shared)) }
                }
            results.all { it.isSuccess } shouldBe true
            results.map { it.getOrThrow().id }.distinct() shouldHaveSize 1
            f.dispatchRows(s.meetingId) shouldHaveSize 1
        }

        test("the rate limiter refuses before anything is read") {
            val s = InvitationScene(f)
            on(s)
            val limiter =
                network.lapis.cloud.server.federation
                    .FederationInboxRateLimiter(maxRequests = 1, window = kotlin.time.Duration.parse("1m"))
            runBlocking { f.service(who = s.chair, limiter = limiter).previewMeetingInvitation(s.meetingId.toString()) }
            shouldThrow<network.lapis.cloud.shared.rpc.RateLimitedException> {
                runBlocking { f.service(who = s.chair, limiter = limiter).previewMeetingInvitation(s.meetingId.toString()) }
            }
        }

        test("the switch: ADMIN only, needs the acknowledgement, a change is audited, switching off keeps the acknowledgement") {
            val s = InvitationScene(f)
            val admin = f.fx.newMember(role = network.lapis.cloud.shared.domain.AccountRole.ADMIN)
            f.resetSwitch()
            shouldThrow<ForbiddenException> {
                runBlocking { f.service(who = s.chair).setMeetingInvitationMailSwitch(enabled = true, statuteAcknowledged = true) }
            }
            shouldThrow<BadRequestException> {
                runBlocking { f.service(who = admin).setMeetingInvitationMailSwitch(enabled = true, statuteAcknowledged = false) }
            }
            val onState = runBlocking { f.service(who = admin).setMeetingInvitationMailSwitch(enabled = true, statuteAcknowledged = true) }
            onState.enabled shouldBe true
            onState.statuteAcknowledged shouldBe true
            val offState =
                runBlocking { f.service(who = admin).setMeetingInvitationMailSwitch(enabled = false, statuteAcknowledged = false) }
            offState.enabled shouldBe false
            offState.statuteAcknowledged shouldBe true
            // switching on again needs no second acknowledgement
            runBlocking {
                f
                    .service(
                        who = admin,
                    ).setMeetingInvitationMailSwitch(enabled = true, statuteAcknowledged = false)
            }.enabled shouldBe
                true
            f.resetSwitch()
        }
    })

private fun Throwable?.shouldBeInstanceOfConflict() {
    (this is ConflictException) shouldBe true
}

/** Runs [action] on two threads released at the same moment; each gets its own random request id. */
private fun raceTwo(
    action: (Uuid) -> network.lapis.cloud.shared.domain.MeetingInvitationDispatchDto,
): List<Result<network.lapis.cloud.shared.domain.MeetingInvitationDispatchDto>> {
    val pool = Executors.newFixedThreadPool(2)
    try {
        val start = CountDownLatch(1)
        val futures =
            List(2) {
                pool.submit<Result<network.lapis.cloud.shared.domain.MeetingInvitationDispatchDto>> {
                    start.await()
                    runCatching { action(Uuid.random()) }
                }
            }
        start.countDown()
        return futures.map { it.get(60, TimeUnit.SECONDS) }
    } finally {
        pool.shutdownNow()
    }
}
