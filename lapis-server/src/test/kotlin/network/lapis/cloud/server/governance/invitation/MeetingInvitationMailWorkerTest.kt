package network.lapis.cloud.server.governance.invitation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.mail.plusDuration
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MeetingInvitationDeliveryStatus
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchInput
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchStatus
import network.lapis.cloud.shared.domain.MeetingInvitationErrorClass
import network.lapis.cloud.shared.domain.MeetingStatus
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** V1.9.374 -- the send worker: claim/send/record, retry classes, abandoned claims, switch off, ineligible recipients, the audit of the end. */
class MeetingInvitationMailWorkerTest :
    FunSpec({
        val f = InvitationFixture()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec {
            f.cleanup()
        }

        val config =
            MeetingInvitationMailConfig(
                workerEnabled = true,
                pollIntervalSeconds = 30,
                batchSize = 50,
                maxAttempts = 3,
                claimTimeoutSeconds = 600,
                retryBaseSeconds = 60,
            )

        fun worker(
            sender: ScriptedSender,
            now: () -> LocalDateTime = { INVITATION_NOW },
        ) = MeetingInvitationMailWorker(config = config, sender = sender, clock = now)

        /** A dispatch for a fresh scene; returns its id. */
        fun dispatched(s: InvitationScene): Uuid {
            f.switchOn(s.chair)
            val p = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            val d =
                runBlocking {
                    f.service(who = s.chair).dispatchMeetingInvitation(
                        MeetingInvitationDispatchInput(
                            meetingId = s.meetingId.toString(),
                            clientRequestId = Uuid.random().toString(),
                            previewHash = p.previewHash,
                        ),
                    )
                }
            return Uuid.parse(d.id)
        }

        fun email(
            s: InvitationScene,
            who: network.lapis.cloud.server.security.CurrentMember,
        ) = transaction {
            network.lapis.cloud.server.db.generated.MemberTable
                .selectAll()
                .where { network.lapis.cloud.server.db.generated.MemberTable.id eq who.memberId }
                .single()[network.lapis.cloud.server.db.generated.MemberTable.email]
        }

        test(
            "happy path: every addressed member gets exactly the frozen text, then the dispatch is DONE, its slot is free and the end is audited",
        ) {
            val s = InvitationScene(f)
            val id = dispatched(s)
            val sender = ScriptedSender()
            worker(sender).tick()
            sender.calledInsideTransaction shouldBe false
            sender.calls.map { it.first }.toSet() shouldBe setOf(email(s, s.chair), email(s, s.secretary), email(s, s.plain))
            sender.calls.map { it.second }.toSet() shouldHaveSize 1
            f.deliveries(id).count { it.value == MeetingInvitationDeliveryStatus.SENT } shouldBe 3
            f.dispatchStatus(id) shouldBe MeetingInvitationDispatchStatus.DONE
            transaction {
                MeetingInvitationDispatchTable
                    .selectAll()
                    .where {
                        MeetingInvitationDispatchTable.id eq id
                    }.single()[MeetingInvitationDispatchTable.activeSlot]
            } shouldBe null
            val audit = f.audits(type = AuditEntityType.MEETING_INVITATION, entityId = id)
            audit shouldHaveSize 2
            audit.last() shouldNotContain "@"
            // a second pass sends nothing more
            sender.calls.clear()
            worker(sender).tick()
            sender.calls shouldHaveSize 0
        }

        test("a transient failure is retried only after the backoff, then succeeds") {
            val s = InvitationScene(f)
            val id = dispatched(s)
            val flaky = email(s, s.plain)
            val sender =
                ScriptedSender { to, n ->
                    if (to == flaky &&
                        n == 1
                    ) {
                        InvitationSendOutcome.TRANSIENT
                    } else {
                        InvitationSendOutcome.ACCEPTED
                    }
                }
            worker(sender).tick()
            f.deliveries(id).getValue(s.plain.memberId) shouldBe MeetingInvitationDeliveryStatus.PENDING
            f.dispatchStatus(id) shouldBe MeetingInvitationDispatchStatus.SENDING
            sender.calls.count { it.first == flaky } shouldBe 1
            // before the backoff elapsed: nothing
            worker(sender, now = { INVITATION_NOW.plusDuration(30.seconds) }).tick()
            sender.calls.count { it.first == flaky } shouldBe 1
            // after it: second attempt succeeds
            worker(sender, now = { INVITATION_NOW.plusDuration(2.minutes) }).tick()
            sender.calls.count { it.first == flaky } shouldBe 2
            f.deliveries(id).getValue(s.plain.memberId) shouldBe MeetingInvitationDeliveryStatus.SENT
            f.dispatchStatus(id) shouldBe MeetingInvitationDispatchStatus.DONE
        }

        test("endless transient failures end in FAILED / TRANSIENT_EXHAUSTED after maxAttempts, never more") {
            val s = InvitationScene(f)
            val id = dispatched(s)
            val bad = email(s, s.plain)
            val sender = ScriptedSender { to, _ -> if (to == bad) InvitationSendOutcome.TRANSIENT else InvitationSendOutcome.ACCEPTED }
            var t = INVITATION_NOW
            repeat(6) {
                worker(sender, now = { t }).tick()
                t = t.plusDuration(10.minutes)
            }
            sender.calls.count { it.first == bad } shouldBe 3
            f.deliveries(id).getValue(s.plain.memberId) shouldBe MeetingInvitationDeliveryStatus.FAILED
            val error =
                transaction {
                    MeetingInvitationDeliveryTable
                        .selectAll()
                        .where {
                            (MeetingInvitationDeliveryTable.dispatchId eq id) and
                                (MeetingInvitationDeliveryTable.memberId eq s.plain.memberId)
                        }.single()[MeetingInvitationDeliveryTable.errorClass]
                }
            error shouldBe MeetingInvitationErrorClass.TRANSIENT_EXHAUSTED
            f.dispatchStatus(id) shouldBe MeetingInvitationDispatchStatus.DONE
        }

        test("a permanent refusal and an invalid address fail at once with their own error class; a throwing sender counts as transient") {
            val s = InvitationScene(f)
            val id = dispatched(s)
            val permanent = email(s, s.secretary)
            val invalid = email(s, s.plain)
            val throwing = email(s, s.chair)
            val sender =
                ScriptedSender { to, _ ->
                    when (to) {
                        permanent -> InvitationSendOutcome.PERMANENT
                        invalid -> InvitationSendOutcome.INVALID_ADDRESS
                        throwing -> throw IllegalStateException("boom")
                        else -> InvitationSendOutcome.ACCEPTED
                    }
                }
            worker(sender).tick()

            fun errorOf(member: Uuid) =
                transaction {
                    MeetingInvitationDeliveryTable
                        .selectAll()
                        .where { (MeetingInvitationDeliveryTable.dispatchId eq id) and (MeetingInvitationDeliveryTable.memberId eq member) }
                        .single()[MeetingInvitationDeliveryTable.errorClass]
                }
            f.deliveries(id).getValue(s.secretary.memberId) shouldBe MeetingInvitationDeliveryStatus.FAILED
            errorOf(s.secretary.memberId) shouldBe MeetingInvitationErrorClass.PERMANENT
            errorOf(s.plain.memberId) shouldBe MeetingInvitationErrorClass.INVALID_ADDRESS
            f.deliveries(id).getValue(s.chair.memberId) shouldBe MeetingInvitationDeliveryStatus.PENDING
            sender.calls.count { it.first == permanent } shouldBe 1
        }

        test("an abandoned claim is INTERRUPTED / DELIVERY_UNCERTAIN and is never resent") {
            val s = InvitationScene(f)
            val id = dispatched(s)
            transaction {
                MeetingInvitationDeliveryTable.update({
                    (MeetingInvitationDeliveryTable.dispatchId eq id) and (MeetingInvitationDeliveryTable.memberId eq s.plain.memberId)
                }) {
                    it[claimedAt] = INVITATION_NOW.plusDuration((-20).minutes)
                    it[attemptCount] = 1
                }
            }
            val sender = ScriptedSender()
            worker(sender).tick()
            f.deliveries(id).getValue(s.plain.memberId) shouldBe MeetingInvitationDeliveryStatus.INTERRUPTED
            sender.calls.none { it.first == email(s, s.plain) } shouldBe true
            f.dispatchStatus(id) shouldBe MeetingInvitationDispatchStatus.DONE
        }

        test("a fresh claim is left alone (another worker is still sending it)") {
            val s = InvitationScene(f)
            val id = dispatched(s)
            transaction {
                MeetingInvitationDeliveryTable.update({
                    (MeetingInvitationDeliveryTable.dispatchId eq id) and (MeetingInvitationDeliveryTable.memberId eq s.plain.memberId)
                }) { it[claimedAt] = INVITATION_NOW }
            }
            val sender = ScriptedSender()
            worker(sender).tick()
            f.deliveries(id).getValue(s.plain.memberId) shouldBe MeetingInvitationDeliveryStatus.PENDING
            f.dispatchStatus(id) shouldBe MeetingInvitationDispatchStatus.SENDING
        }

        test("switching the mail off cancels the open deliveries: nothing is sent and the dispatch does not stay active") {
            val s = InvitationScene(f)
            val id = dispatched(s)
            f.switchOff(s.chair)
            val sender = ScriptedSender()
            worker(sender).tick()
            sender.calls shouldHaveSize 0
            f.deliveries(id).count { it.value == MeetingInvitationDeliveryStatus.CANCELLED } shouldBe 3
            f.dispatchStatus(id) shouldBe MeetingInvitationDispatchStatus.DONE
        }

        test("a Sitzung that is no longer planned, and a member who left, are not mailed") {
            val s = InvitationScene(f)
            val id = dispatched(s)
            f.fx.setStatus(meetingId = s.meetingId, status = MeetingStatus.CANCELLED)
            val sender = ScriptedSender()
            worker(sender).tick()
            sender.calls shouldHaveSize 0
            f.deliveries(id).count { it.value == MeetingInvitationDeliveryStatus.CANCELLED } shouldBe 3

            val s2 = InvitationScene(f)
            val id2 = dispatched(s2)
            transaction {
                network.lapis.cloud.server.db.generated.MemberTable.update({
                    network.lapis.cloud.server.db.generated.MemberTable.id eq
                        s2.plain.memberId
                }) {
                    it[status] = network.lapis.cloud.shared.domain.MemberStatus.WITHDRAWN
                }
            }
            worker(sender).tick()
            f.deliveries(id2).getValue(s2.plain.memberId) shouldBe MeetingInvitationDeliveryStatus.SKIPPED_INELIGIBLE
            f.deliveries(id2).getValue(s2.chair.memberId) shouldBe MeetingInvitationDeliveryStatus.SENT
        }

        test("the worker never starts by itself: the env switch is off by default, the batch is bounded") {
            MeetingInvitationMailConfig.load { null }.workerEnabled shouldBe false
            MeetingInvitationMailConfig
                .load {
                    if (it ==
                        "LAPIS_MEETING_INVITATION_WORKER_ENABLED"
                    ) {
                        "true"
                    } else {
                        null
                    }
                }.workerEnabled shouldBe
                true
            MeetingInvitationMailConfig.load { if (it == "LAPIS_MEETING_INVITATION_BATCH") "999999" else null }.batchSize shouldBe 1000
            MeetingInvitationMailConfig
                .load {
                    if (it ==
                        "LAPIS_MEETING_INVITATION_POLL_INTERVAL_SECONDS"
                    ) {
                        "1"
                    } else {
                        null
                    }
                }.pollIntervalSeconds shouldBe
                5
        }
    })
