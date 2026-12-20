package network.lapis.cloud.server.governance.invitation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentStore
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentSwitch
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.InvitationConsentEvidence
import network.lapis.cloud.shared.domain.MeetingInvitationDeliveryStatus
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchInput
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchStatus
import network.lapis.cloud.shared.domain.MeetingInvitationGapReason
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/** V1.9.378 -- the consent requirement in preview, dispatch, worker, the gap list and the two switches. */
class InvitationConsentDispatchTest :
    FunSpec({
        val f = InvitationFixture()

        beforeSpec { DatabaseConfig.connect() }
        afterTest { f.resetSwitch() }
        afterSpec { f.cleanup() }

        fun consent(
            member: CurrentMember,
            by: CurrentMember,
        ) = transaction {
            InvitationConsentStore.grant(
                memberId = member.memberId,
                address = "msx-${member.memberId}@example.org",
                evidence = InvitationConsentEvidence.WRITTEN_ON_FILE,
                grantedOn = INVITATION_NOW.date,
                reference = null,
                actor = by.memberId,
                now = INVITATION_NOW,
            )
        }

        fun revoke(member: CurrentMember) =
            transaction {
                InvitationConsentStore.revoke(
                    memberId = member.memberId,
                    actor = member.memberId,
                    evidence = InvitationConsentEvidence.SELF_ONLINE,
                    now = INVITATION_NOW,
                )
            }

        fun preview(s: InvitationScene) = runBlocking { f.service(who = s.chair).previewMeetingInvitation(s.meetingId.toString()) }

        fun dispatch(s: InvitationScene): Uuid {
            val p = preview(s)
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

        fun gaps(s: InvitationScene) = runBlocking { f.service(who = s.chair).getMeetingInvitationGaps(s.meetingId.toString()) }

        fun on(s: InvitationScene) {
            f.switchOn(s.chair)
            f.requireConsent()
        }

        fun config() =
            MeetingInvitationMailConfig(
                workerEnabled = true,
                pollIntervalSeconds = 30,
                batchSize = 50,
                maxAttempts = 3,
                claimTimeoutSeconds = 600,
                retryBaseSeconds = 60,
            )

        fun work(sender: ScriptedSender) =
            MeetingInvitationMailWorker(config = config(), sender = sender, clock = { INVITATION_NOW }).tick()

        test("without any consent the dispatch is refused and nothing is written") {
            val s = InvitationScene(f)
            on(s)
            val p = preview(s)
            p.recipientCount shouldBe 0
            p.skippedNoConsent shouldBe 3
            p.consentRequired shouldBe true
            shouldThrow<ConflictException> { dispatch(s) }.message shouldContain "Einwilligung"
            f.dispatchRows(s.meetingId) shouldHaveSize 0
        }

        test("only members with a consent are mailed; the others are recorded as skipped and listed with their reason") {
            val s = InvitationScene(f)
            on(s)
            consent(s.chair, s.chair)
            consent(s.secretary, s.chair)
            revoke(s.secretary)
            val p = preview(s)
            p.recipientCount shouldBe 1
            p.skippedNoConsent shouldBe 2
            p.skippedNoAddress shouldBe 1
            val id = dispatch(s)
            val deliveries = f.deliveries(id)
            deliveries[s.chair.memberId] shouldBe MeetingInvitationDeliveryStatus.PENDING
            deliveries[s.secretary.memberId] shouldBe MeetingInvitationDeliveryStatus.SKIPPED_NO_CONSENT
            deliveries[s.plain.memberId] shouldBe MeetingInvitationDeliveryStatus.SKIPPED_NO_CONSENT
            val sender = ScriptedSender()
            work(sender)
            sender.calls.map { it.first } shouldBe listOf("msx-${s.chair.memberId}@example.org")
            f.audits(type = AuditEntityType.MEETING_INVITATION, entityId = id).forEach {
                it shouldContain "\"skippedNoConsent\":2"
                it shouldNotContain "@"
            }

            val list = gaps(s)
            list.consentRequired shouldBe true
            list.dispatched shouldBe true
            list.audienceCount shouldBe 4
            list.sentCount shouldBe 1
            list.entries.associate { Uuid.parse(it.memberId) to it.reason } shouldBe
                mapOf(
                    s.secretary.memberId to MeetingInvitationGapReason.CONSENT_REVOKED,
                    s.plain.memberId to MeetingInvitationGapReason.NO_CONSENT,
                    s.noAddress.memberId to MeetingInvitationGapReason.NO_ADDRESS,
                )
        }

        test("a consent withdrawn after queueing stops the mail") {
            val s = InvitationScene(f)
            on(s)
            listOf(s.chair, s.secretary, s.plain).forEach { consent(it, s.chair) }
            val id = dispatch(s)
            revoke(s.plain)
            val sender = ScriptedSender()
            work(sender)
            sender.calls shouldHaveSize 2
            f.deliveries(id)[s.plain.memberId] shouldBe MeetingInvitationDeliveryStatus.SKIPPED_NO_CONSENT
            f.dispatchStatus(id) shouldBe MeetingInvitationDispatchStatus.DONE
        }

        test("a dispatch queued under the requirement keeps it even when the requirement is switched off afterwards") {
            val s = InvitationScene(f)
            on(s)
            listOf(s.chair, s.secretary, s.plain).forEach { consent(it, s.chair) }
            val id = dispatch(s)
            transaction { InvitationConsentSwitch.setRequired(false) }
            revoke(s.plain)
            val sender = ScriptedSender()
            work(sender)
            sender.calls shouldHaveSize 2
            f.deliveries(id)[s.plain.memberId] shouldBe MeetingInvitationDeliveryStatus.SKIPPED_NO_CONSENT
        }

        test("switching the requirement on after queueing applies to what is still pending") {
            val s = InvitationScene(f)
            f.switchOn(s.chair)
            val id = dispatch(s)
            f.requireConsent()
            val sender = ScriptedSender()
            work(sender)
            sender.calls shouldHaveSize 0
            f.deliveries(id).values.count { it == MeetingInvitationDeliveryStatus.SKIPPED_NO_CONSENT } shouldBe 3
        }

        test("without the requirement the gap list only names members that cannot be reached") {
            val s = InvitationScene(f)
            f.switchOn(s.chair)
            val list = gaps(s)
            list.consentRequired shouldBe false
            list.entries.map { it.reason } shouldBe listOf(MeetingInvitationGapReason.NO_ADDRESS)
        }

        test("the gap list is refused to someone who may not manage the committee") {
            val s = InvitationScene(f)
            on(s)
            shouldThrow<ForbiddenException> {
                runBlocking { f.service(who = s.secretary).getMeetingInvitationGaps(s.meetingId.toString()) }
            }
        }

        test("the two consent switches are reserved to administrators, audited once per change, and off by default for online consents") {
            val s = InvitationScene(f)
            val admin = f.fx.newMember(role = AccountRole.ADMIN)
            val board = f.fx.newMember(role = AccountRole.BOARD)
            listOf(board, s.chair).forEach { who ->
                shouldThrow<ForbiddenException> { runBlocking { f.service(who = who).setMeetingInvitationConsentRequired(false) } }
                shouldThrow<ForbiddenException> {
                    runBlocking { f.service(who = who).setMeetingInvitationOnlineConsentAccepted(true) }
                }
            }
            val state = transaction { InvitationConsentSwitch.state() }
            state shouldBe InvitationConsentSwitch.State(required = true, onlineAccepted = false)
            val off = runBlocking { f.service(who = admin).setMeetingInvitationConsentRequired(false) }
            off.consentRequired shouldBe false
            runBlocking { f.service(who = admin).setMeetingInvitationConsentRequired(false) }
            runBlocking { f.service(who = admin).setMeetingInvitationOnlineConsentAccepted(true) }.onlineConsentAccepted shouldBe true
            transaction {
                network.lapis.cloud.server.db.generated.AuditLogEntryTable
                    .selectAll()
                    .where { network.lapis.cloud.server.db.generated.AuditLogEntryTable.actorMemberId eq admin.memberId }
                    .count()
            } shouldBe 2
        }
    })
