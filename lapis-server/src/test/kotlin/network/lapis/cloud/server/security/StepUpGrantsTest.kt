package network.lapis.cloud.server.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.shared.domain.StepUpPurpose
import network.lapis.cloud.shared.domain.requiresSubject
import kotlin.uuid.Uuid

/** V1.9.403: a confirmation is bound to the object it is about. */
class StepUpGrantsTest :
    FunSpec({
        val member = Uuid.random()
        val purpose = StepUpPurpose.FEDERATION_KEY_REVOKE

        test("only the same subject is accepted, and the attempt uses the confirmation up") {
            val grants = StepUpGrants()
            grants.grant(sessionTokenHash = "s", memberId = member, purpose = purpose, subject = "kid-a")
            grants.consume(sessionTokenHash = "s", memberId = member, purpose = purpose, subject = "kid-b") shouldBe false
            grants.consume(sessionTokenHash = "s", memberId = member, purpose = purpose, subject = "kid-a") shouldBe false
            grants.grant(sessionTokenHash = "s", memberId = member, purpose = purpose, subject = "kid-a")
            grants.consume(sessionTokenHash = "s", memberId = member, purpose = purpose) shouldBe false
            grants.grant(sessionTokenHash = "s", memberId = member, purpose = purpose, subject = "kid-a")
            grants.consume(sessionTokenHash = "s", memberId = member, purpose = purpose, subject = "kid-a") shouldBe true
        }

        test("a confirmation with a subject never serves the backup functions") {
            val grants = StepUpGrants()
            grants.grant(sessionTokenHash = "s", memberId = member, purpose = StepUpPurpose.BACKUP_EXPORT, subject = "x")
            grants.consumeAny(sessionTokenHash = "s", memberId = member, purposes = setOf(StepUpPurpose.BACKUP_EXPORT)) shouldBe false
        }

        test("V1.9.404: the reopen confirmation is bound to one year of four digits and works once") {
            canonicalStepUpSubject(purpose = StepUpPurpose.FISCAL_YEAR_REOPEN, subject = "2025") shouldBe "2025"
            listOf("25", "1899", "10000", "abcd", "", " 2025").forEach {
                canonicalStepUpSubject(purpose = StepUpPurpose.FISCAL_YEAR_REOPEN, subject = it) shouldBe null
            }
            val grants = StepUpGrants()

            fun grant() =
                grants.grant(sessionTokenHash = "y", memberId = member, purpose = StepUpPurpose.FISCAL_YEAR_REOPEN, subject = "2025")

            fun consume(year: String) =
                grants.consume(sessionTokenHash = "y", memberId = member, purpose = StepUpPurpose.FISCAL_YEAR_REOPEN, subject = year)
            // A wrong year uses the confirmation up as well.
            grant()
            consume("2024") shouldBe false
            consume("2025") shouldBe false
            grant()
            consume("2025") shouldBe true
            consume("2025") shouldBe false
        }

        test("which purposes need a subject, and how a subject is canonicalised") {
            StepUpPurpose.entries.filter { it.requiresSubject() } shouldBe
                listOf(
                    StepUpPurpose.FEDERATION_KEY_REVOKE,
                    StepUpPurpose.FEDERATION_POOL_REMOVE,
                    StepUpPurpose.FEDERATION_ANCHOR_REMOVE,
                    StepUpPurpose.FEDERATION_RELATIONSHIP_END,
                    StepUpPurpose.FISCAL_YEAR_REOPEN,
                )
            canonicalStepUpSubject(purpose = StepUpPurpose.FEDERATION_POOL_REMOVE, subject = "https://A.Example/") shouldBe
                "https://a.example"
            canonicalStepUpSubject(purpose = StepUpPurpose.FEDERATION_RELATIONSHIP_END, subject = "not-a-uuid") shouldBe null
            canonicalStepUpSubject(purpose = StepUpPurpose.FEDERATION_KEY_REVOKE, subject = "a b") shouldBe null
            canonicalStepUpSubject(purpose = StepUpPurpose.BACKUP_EXPORT, subject = "x") shouldBe null
        }
    })
