package network.lapis.cloud.server.governance.invitation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import network.lapis.cloud.server.crypto.SecretBox
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.MailOutboxTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.mail.MailDispatcher
import network.lapis.cloud.server.mail.NoOpMailTransport
import network.lapis.cloud.server.mail.budget.MailBudgetStore
import network.lapis.cloud.server.mail.outbox.MailOutbox
import network.lapis.cloud.server.mail.outbox.MailOutboxStatus
import network.lapis.cloud.server.mail.outbox.MailRecipientHasher
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MeetingInvitationDeliveryStatus
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchInput
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchKind
import network.lapis.cloud.shared.rpc.ConflictException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/**
 * V1.9.374 review round 3 -- ACCEPTED means "row really in the durable outbox", the switch needs a durable outbox, and a dispatch that invited
 * nobody (cancelled / failed) does not turn the next one into a mere "change".
 */
class MeetingInvitationDurabilityTest :
    FunSpec({
        val f = InvitationFixture()
        val testConfig =
            MeetingInvitationMailConfig(
                workerEnabled = true,
                pollIntervalSeconds = 30,
                batchSize = 50,
                maxAttempts = 3,
                claimTimeoutSeconds = 600,
                retryBaseSeconds = 60,
            )
        val key = ByteArray(SecretBox.KEY_SIZE_BYTES) { (it + 7).toByte() }

        beforeSpec { DatabaseConfig.connect() }
        afterSpec {
            f.cleanup()
        }

        fun queuedRows(): Int =
            transaction {
                MailOutboxTable
                    .selectAll()
                    .where { MailOutboxTable.status eq MailOutboxStatus.QUEUED }
                    .count()
                    .toInt()
            }

        fun outbox(maxQueued: Int) =
            MailOutbox(
                secretBox = SecretBox(key),
                lookupHasher = MailRecipientHasher(key),
                budget = MailBudgetStore(null),
                transport = NoOpMailTransport(),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                maxQueued = maxQueued,
            )

        test("sender: ACCEPTED only when the mail row really exists; a full outbox is TRANSIENT and writes nothing") {
            val before = queuedRows()
            val roomy = MailDispatcher(transport = NoOpMailTransport(), outbox = outbox(maxQueued = before + 10))
            MailDispatcherInvitationSender(roomy).send(to = "a@example.org", subject = "s", bodyText = "b") shouldBe
                InvitationSendOutcome.ACCEPTED
            queuedRows() shouldBe before + 1
            roomy.shutdown()

            val full = MailDispatcher(transport = NoOpMailTransport(), outbox = outbox(maxQueued = queuedRows()))
            MailDispatcherInvitationSender(full).send(to = "b@example.org", subject = "s", bodyText = "b") shouldBe
                InvitationSendOutcome.TRANSIENT
            queuedRows() shouldBe before + 1
            full.shutdown()
        }

        test("sender: without a durable outbox nothing is accepted (the in-memory queue proves nothing)") {
            val memoryOnly = MailDispatcher(transport = NoOpMailTransport())
            memoryOnly.hasDurableOutbox shouldBe false
            MailDispatcherInvitationSender(memoryOnly).send(to = "a@example.org", subject = "s", bodyText = "b") shouldBe
                InvitationSendOutcome.TRANSIENT
            memoryOnly.shutdown()
        }

        test("switch: cannot be turned on without a durable outbox, can still be turned off") {
            val admin = f.fx.newMember(role = AccountRole.ADMIN)
            f.resetSwitch()
            shouldThrow<ConflictException> {
                runBlocking {
                    f
                        .service(
                            who = admin,
                            durableOutbox = false,
                        ).setMeetingInvitationMailSwitch(enabled = true, statuteAcknowledged = true)
                }
            }.message shouldContain "dauerhafte"
            runBlocking { f.service(who = admin, durableOutbox = false).getMeetingInvitationMailSwitch() }.enabled shouldBe false
            runBlocking {
                f
                    .service(
                        who = admin,
                    ).setMeetingInvitationMailSwitch(enabled = true, statuteAcknowledged = true)
            }.enabled shouldBe
                true
            runBlocking {
                f
                    .service(
                        who = admin,
                        durableOutbox = false,
                    ).setMeetingInvitationMailSwitch(enabled = false, statuteAcknowledged = false)
            }.enabled shouldBe false
            f.resetSwitch()
        }

        fun dispatchOf(
            s: InvitationScene,
            previewHash: String,
        ) = runBlocking {
            f.service(who = s.chair).dispatchMeetingInvitation(
                MeetingInvitationDispatchInput(
                    meetingId = s.meetingId.toString(),
                    clientRequestId = Uuid.random().toString(),
                    previewHash = previewHash,
                ),
            )
        }

        test("a dispatch cancelled by the switch invited nobody: the next one is still the invitation, not a refused 'nothing changed'") {
            val s = InvitationScene(f)
            f.switchOn(s.chair)
            val first = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            first.kind shouldBe MeetingInvitationDispatchKind.INITIAL
            val d1 = dispatchOf(s, first.previewHash)
            f.switchOff(s.chair)
            MeetingInvitationMailWorker(
                config = testConfig,
                sender = ScriptedSender(),
                clock = { INVITATION_NOW },
            ).tick()
            f.deliveries(Uuid.parse(d1.id)).values.count { it == MeetingInvitationDeliveryStatus.CANCELLED } shouldBe 3

            f.switchOn(s.chair)
            val second = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            second.changedFields shouldBe emptyList()
            second.recipientCount shouldBe 3
            second.bodyText shouldBe first.bodyText
            second.subject shouldBe first.subject
            val d2 = dispatchOf(s, second.previewHash)
            val sender = ScriptedSender()
            MeetingInvitationMailWorker(
                config = testConfig,
                sender = sender,
                clock = { INVITATION_NOW },
            ).tick()
            f.deliveries(Uuid.parse(d2.id)).values.count { it == MeetingInvitationDeliveryStatus.SENT } shouldBe 3
        }

        test("explicit resend: recipients not reached get the invitation, those already reached do not, and nothing left means 'refused'") {
            val s = InvitationScene(f)
            f.switchOn(s.chair)
            val first = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            val d1 = dispatchOf(s, first.previewHash)
            val failing = transaction { MemberTable.selectAll().where { MemberTable.id eq s.plain.memberId }.single()[MemberTable.email] }
            val cfg = testConfig
            MeetingInvitationMailWorker(
                config = cfg,
                sender =
                    ScriptedSender(outcome = { to, _ ->
                        if (to == failing) InvitationSendOutcome.PERMANENT else InvitationSendOutcome.ACCEPTED
                    }),
                clock = { INVITATION_NOW },
            ).tick()
            f.deliveries(Uuid.parse(d1.id)).getValue(s.plain.memberId) shouldBe MeetingInvitationDeliveryStatus.FAILED

            val resend = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            resend.kind shouldBe MeetingInvitationDispatchKind.UPDATE
            resend.changedFields shouldBe emptyList()
            resend.recipientCount shouldBe 1
            resend.bodyText shouldBe first.bodyText
            val d2 = dispatchOf(s, resend.previewHash)
            val sender = ScriptedSender()
            MeetingInvitationMailWorker(config = cfg, sender = sender, clock = { INVITATION_NOW }).tick()
            sender.calls.map { it.first } shouldBe listOf(failing)
            f.deliveries(Uuid.parse(d2.id)).getValue(s.plain.memberId) shouldBe MeetingInvitationDeliveryStatus.SENT

            // everybody is reached now: a further dispatch without any change is refused
            val again = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }
            again.recipientCount shouldBe 0
            shouldThrow<ConflictException> { dispatchOf(s, again.previewHash) }.message shouldContain "nichts geändert"
        }
    })
