package network.lapis.cloud.server.governance.invitation.consent

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.invitation.INVITATION_NOW
import network.lapis.cloud.server.governance.invitation.InvitationFixture
import network.lapis.cloud.server.mail.MailProviderState
import network.lapis.cloud.server.rpc.InvitationConsentService
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.InvitationConsentEvidence
import network.lapis.cloud.shared.domain.InvitationConsentGap
import network.lapis.cloud.shared.domain.RecordWrittenInvitationConsentInput
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.PeerProtectionDeniedException
import network.lapis.cloud.shared.rpc.RateLimitedException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private val TODAY = LocalDate(2030, 1, 10)

/** V1.9.378 -- the consent RPC service: own grant/revoke, the written record of the board, rights, validation, audit without personal data. */
class InvitationConsentServiceTest :
    FunSpec({
        val f = InvitationFixture()
        val notified = mutableListOf<Pair<Uuid, Uuid>>()

        beforeSpec { DatabaseConfig.connect() }
        afterTest {
            f.resetSwitch()
            notified.clear()
        }
        afterSpec { f.cleanup() }

        fun service(
            who: CurrentMember,
            limiter: FederationInboxRateLimiter = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes),
        ) = InvitationConsentService(
            memberSource = { who },
            rateLimiter = limiter,
            mailProviderState = MailProviderState.NotConfigured,
            notifyTargetAdmin = { target, actor, _ -> notified += target to actor },
            clock = { INVITATION_NOW },
            today = { TODAY },
        )

        fun emailOf(m: CurrentMember) =
            transaction { MemberTable.select(MemberTable.email).where { MemberTable.id eq m.memberId }.single()[MemberTable.email] }

        fun verify(m: CurrentMember) =
            transaction { MemberTable.update({ MemberTable.id eq m.memberId }) { it[emailVerifiedAt] = INVITATION_NOW } }

        fun written(
            m: CurrentMember,
            address: String = emailOf(m),
            grantedOn: LocalDate = TODAY,
            reference: String? = null,
        ) = RecordWrittenInvitationConsentInput(
            memberId = m.memberId.toString(),
            address = address,
            grantedOn = grantedOn,
            reference = reference,
        )

        fun consentAudits(memberId: Uuid): List<String> =
            transaction { InvitationConsentStore.history(memberId) }.flatMap {
                f.audits(
                    type = AuditEntityType.MEMBER_INVITATION_CONSENT,
                    entityId = it[network.lapis.cloud.server.db.generated.MemberInvitationMailConsentTable.id],
                )
            }

        test(
            "own consent: refused while online consents are not accepted or the address is unverified, then granted, idempotent, revoked",
        ) {
            val m = f.fx.newMember()
            f.requireConsent(onlineAccepted = false)
            verify(m)
            shouldThrow<ConflictException> { runBlocking { service(m).grantOwnInvitationConsent() } }

            f.requireConsent(onlineAccepted = true)
            transaction { MemberTable.update({ MemberTable.id eq m.memberId }) { it[emailVerifiedAt] = null } }
            shouldThrow<ConflictException> { runBlocking { service(m).grantOwnInvitationConsent() } }
            runBlocking { service(m).getOwnInvitationConsent() }.gap shouldBe InvitationConsentGap.NONE

            verify(m)
            val granted = runBlocking { service(m).grantOwnInvitationConsent() }
            granted.gap shouldBe null
            granted.active?.evidence shouldBe InvitationConsentEvidence.SELF_ONLINE
            granted.active?.address shouldBe emailOf(m).lowercase()
            val again = runBlocking { service(m).grantOwnInvitationConsent() }
            again.active?.id shouldBe granted.active?.id
            consentAudits(m.memberId) shouldHaveSize 1

            val revoked = runBlocking { service(m).revokeOwnInvitationConsent() }
            revoked.active shouldBe null
            revoked.gap shouldBe InvitationConsentGap.REVOKED
            // nothing left to revoke: no second entry
            runBlocking { service(m).revokeOwnInvitationConsent() }
            val audits = consentAudits(m.memberId)
            audits shouldHaveSize 2
            audits.forEach {
                it shouldNotContain "@"
                it shouldNotContain "MSX Person"
            }
        }

        test("a changed address voids the consent; an online consent stops counting when online consents are no longer accepted") {
            val m = f.fx.newMember()
            verify(m)
            f.requireConsent(onlineAccepted = true)
            runBlocking { service(m).grantOwnInvitationConsent() }

            f.requireConsent(onlineAccepted = false)
            runBlocking { service(m).getOwnInvitationConsent() }.gap shouldBe InvitationConsentGap.ONLINE_NOT_ACCEPTED

            f.requireConsent(onlineAccepted = true)
            val old = emailOf(m)
            f.setEmail(member = m, email = "neu-${m.memberId}@example.org")
            runBlocking { service(m).getOwnInvitationConsent() }.gap shouldBe InvitationConsentGap.ADDRESS_CHANGED
            // back to the old address, written differently: it counts again
            f.setEmail(member = m, email = old.uppercase())
            runBlocking { service(m).getOwnInvitationConsent() }.gap shouldBe null
        }

        test("the board records a written consent: replaces the active one, keeps the history, validates its input") {
            val board = f.fx.newMember(role = AccountRole.BOARD)
            val m = f.fx.newMember()
            f.requireConsent()
            val first = runBlocking { service(board).recordWrittenInvitationConsent(written(m, reference = "  Akte 7  ")) }
            first.gap shouldBe null
            first.history.single().reference shouldBe "Akte 7"
            val second =
                runBlocking { service(board).recordWrittenInvitationConsent(written(m, address = "  ANDERE@example.org ")) }
            second.history shouldHaveSize 2
            second.history.count { it.revokedAt == null } shouldBe 1
            second.history.single { it.revokedAt == null }.address shouldBe "andere@example.org"
            second.gap shouldBe InvitationConsentGap.ADDRESS_CHANGED

            listOf(
                written(m, address = "kein-at-zeichen"),
                written(m, address = "a b@example.org"),
                written(m, address = "x".repeat(250) + "@example.org"),
                written(m, grantedOn = LocalDate(2030, 1, 11)),
                written(m, grantedOn = LocalDate(1989, 12, 31)),
                written(m, reference = "x".repeat(81)),
                written(m, reference = "Akte\n7"),
            ).forEach { input ->
                shouldThrow<BadRequestException> { runBlocking { service(board).recordWrittenInvitationConsent(input) } }
            }

            val revoked = runBlocking { service(board).revokeMemberInvitationConsent(m.memberId.toString()) }
            revoked.history.all { it.revokedAt != null } shouldBe true
            revoked.gap shouldBe InvitationConsentGap.REVOKED
        }

        test("rights: a plain member gets no access to others; unknown, malformed and anonymized ids answer 'not found'") {
            val board = f.fx.newMember(role = AccountRole.BOARD)
            val plain = f.fx.newMember()
            val other = f.fx.newMember()
            shouldThrow<ForbiddenException> { runBlocking { service(plain).getMemberInvitationConsent(other.memberId.toString()) } }
            shouldThrow<ForbiddenException> { runBlocking { service(plain).recordWrittenInvitationConsent(written(other)) } }
            shouldThrow<ForbiddenException> { runBlocking { service(plain).revokeMemberInvitationConsent(other.memberId.toString()) } }
            listOf(Uuid.random().toString(), "nope").forEach { id ->
                shouldThrow<NotFoundException> { runBlocking { service(board).getMemberInvitationConsent(id) } }
                shouldThrow<NotFoundException> { runBlocking { service(board).revokeMemberInvitationConsent(id) } }
            }
            val gone = f.fx.newMember()
            transaction { MemberTable.update({ MemberTable.id eq gone.memberId }) { it[anonymizedAt] = INVITATION_NOW } }
            shouldThrow<NotFoundException> { runBlocking { service(board).getMemberInvitationConsent(gone.memberId.toString()) } }
            shouldThrow<NotFoundException> { runBlocking { service(board).recordWrittenInvitationConsent(written(gone)) } }
        }

        test(
            "peer protection: the board never reads or writes an administrator's consent, another administrator does and the target is told",
        ) {
            val board = f.fx.newMember(role = AccountRole.BOARD)
            val admin = f.fx.newMember(role = AccountRole.ADMIN)
            val otherAdmin = f.fx.newMember(role = AccountRole.ADMIN)
            val masked = runBlocking { service(board).getMemberInvitationConsent(admin.memberId.toString()) }
            masked.protectedTarget shouldBe true
            masked.currentAddress shouldBe null
            masked.history.shouldBeEmpty()
            shouldThrow<PeerProtectionDeniedException> { runBlocking { service(board).recordWrittenInvitationConsent(written(admin)) } }
            notified.shouldBeEmpty()

            runBlocking { service(otherAdmin).recordWrittenInvitationConsent(written(admin)) }.protectedTarget shouldBe false
            notified shouldBe listOf(admin.memberId to otherAdmin.memberId)
        }

        test("writes are throttled per actor, reads are not") {
            val m = f.fx.newMember()
            val limiter = FederationInboxRateLimiter(maxRequests = 1, window = 60.minutes)
            f.requireConsent(onlineAccepted = true)
            verify(m)
            runBlocking { service(m, limiter).grantOwnInvitationConsent() }
            shouldThrow<RateLimitedException> { runBlocking { service(m, limiter).revokeOwnInvitationConsent() } }
            runBlocking { service(m, limiter).getOwnInvitationConsent() }.active shouldNotBe null
        }

        test("concurrent records for one member leave exactly one active row") {
            val board = f.fx.newMember(role = AccountRole.BOARD)
            val m = f.fx.newMember()
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(6)
            val inputs = (1..6).map { written(m, address = "c$it-${m.memberId}@example.org") }
            val futures =
                inputs.map { input ->
                    pool.submit {
                        start.await()
                        // a loser may be told to reload; it must never leave a second active row
                        runCatching { runBlocking { service(board).recordWrittenInvitationConsent(input) } }
                    }
                }
            start.countDown()
            futures.forEach { it.get(60, TimeUnit.SECONDS) }
            pool.shutdown()
            val rows = transaction { InvitationConsentStore.history(m.memberId) }
            rows.count {
                it[network.lapis.cloud.server.db.generated.MemberInvitationMailConsentTable.revokedAt] == null
            } shouldBe 1
        }
    })
