package network.lapis.cloud.server.dsgvo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.MemberInvitationMailConsentTable
import network.lapis.cloud.server.governance.invitation.INVITATION_NOW
import network.lapis.cloud.server.governance.invitation.InvitationFixture
import network.lapis.cloud.server.governance.invitation.consent.InvitationConsentStore
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ErasureMode
import network.lapis.cloud.shared.domain.InvitationConsentEvidence
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/** V1.9.378 -- export and erasure of the consent ledger. */
class InvitationConsentPersonalDataTest :
    FunSpec({
        val f = InvitationFixture()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { f.cleanup() }

        test("the export holds the own consents, only a count for those recorded for others; the erasure removes the subject's rows") {
            val officer = f.fx.newMember(role = AccountRole.BOARD)
            val subject = f.fx.newMember()
            transaction {
                InvitationConsentStore.grant(
                    memberId = subject.memberId,
                    address = "einwilligung-${subject.memberId}@example.org",
                    evidence = InvitationConsentEvidence.WRITTEN_ON_FILE,
                    grantedOn = INVITATION_NOW.date,
                    reference = "Akte 3",
                    actor = officer.memberId,
                    now = INVITATION_NOW,
                )
            }
            (MemberInvitationMailConsentTable in GovernancePersonalData.coveredTables) shouldBe true
            val own = transaction { GovernancePersonalData.exportMember(subject.memberId) }.toString()
            own shouldContain "einwilligung-${subject.memberId}@example.org"
            own shouldContain "Akte 3"
            val officers = transaction { GovernancePersonalData.exportMember(officer.memberId) }.toString()
            officers shouldContain "\"invitationMailConsentsRecordedForOthers\":1"

            transaction { GovernancePersonalData.eraseMember(memberId = officer.memberId, mode = ErasureMode.ANONYMIZE) }
            transaction { InvitationConsentStore.history(subject.memberId) } shouldHaveSize 1
            transaction { GovernancePersonalData.eraseMember(memberId = subject.memberId, mode = ErasureMode.ANONYMIZE) }
            transaction { InvitationConsentStore.history(subject.memberId) }.shouldBeEmpty()
        }
    })
