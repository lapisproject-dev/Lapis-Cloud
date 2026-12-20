package network.lapis.cloud.server.governance.invitation.consent

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.governance.invitation.INVITATION_NOW
import network.lapis.cloud.server.governance.invitation.InvitationFixture
import network.lapis.cloud.shared.domain.InvitationConsentEvidence
import network.lapis.cloud.shared.domain.InvitationConsentGap
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

private enum class Step { GRANT_WRITTEN, GRANT_ONLINE, REVOKE, CHANGE_ADDRESS, RESTORE_ADDRESS }

/** V1.9.378 -- the one place that decides who may be invited by e-mail, checked against a small reference model over random histories. */
class InvitationConsentPolicyTest :
    FunSpec({
        val f = InvitationFixture()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { f.cleanup() }

        test("nobody is affected while no consent is required") {
            val facts = InvitationConsentPolicy.MemberFacts(memberId = Uuid.random(), email = "a@example.org", emailVerified = false)
            transaction {
                InvitationConsentPolicy.gap(
                    facts = facts,
                    settings = InvitationConsentSwitch.State(required = false, onlineAccepted = false),
                )
            } shouldBe null
        }

        test("property: after any history of grants, revocations and address changes the gap matches the reference model") {
            val actor = f.fx.newMember()
            checkAll(
                PropTestConfig(seed = 1_937_800L, iterations = 200),
                Arb.list(Arb.enum<Step>(), 0..6),
                Arb.enum<InvitationConsentSwitchCase>(),
            ) { steps, switches ->
                val m = f.fx.newMember()
                val original = "p-${m.memberId}@example.org"
                var current = original
                var active: Pair<String, InvitationConsentEvidence>? = null
                var everGranted = false
                transaction {
                    for (step in steps) {
                        when (step) {
                            Step.GRANT_WRITTEN, Step.GRANT_ONLINE -> {
                                val evidence =
                                    if (step == Step.GRANT_ONLINE) {
                                        InvitationConsentEvidence.SELF_ONLINE
                                    } else {
                                        InvitationConsentEvidence.WRITTEN_ON_FILE
                                    }
                                InvitationConsentStore.grant(
                                    memberId = m.memberId,
                                    address = current.uppercase(),
                                    evidence = evidence,
                                    grantedOn = INVITATION_NOW.date,
                                    reference = null,
                                    // an online consent is only ever recorded by the member (CHECK)
                                    actor = if (step == Step.GRANT_ONLINE) m.memberId else actor.memberId,
                                    now = INVITATION_NOW,
                                )
                                active = current to evidence
                                everGranted = true
                            }
                            Step.REVOKE -> {
                                InvitationConsentStore.revoke(
                                    memberId = m.memberId,
                                    actor = actor.memberId,
                                    evidence = InvitationConsentEvidence.WRITTEN_ON_FILE,
                                    now = INVITATION_NOW,
                                )
                                active = null
                            }
                            Step.CHANGE_ADDRESS -> current = "q-${m.memberId}@example.org"
                            Step.RESTORE_ADDRESS -> current = original
                        }
                    }
                    val state =
                        InvitationConsentSwitch.State(required = true, onlineAccepted = switches == InvitationConsentSwitchCase.ONLINE_ON)
                    val expected =
                        active.let {
                            when {
                                it == null -> if (everGranted) InvitationConsentGap.REVOKED else InvitationConsentGap.NONE
                                it.first != current -> InvitationConsentGap.ADDRESS_CHANGED
                                it.second == InvitationConsentEvidence.SELF_ONLINE && !state.onlineAccepted ->
                                    InvitationConsentGap.ONLINE_NOT_ACCEPTED
                                else -> null
                            }
                        }
                    InvitationConsentPolicy.gap(
                        facts = InvitationConsentPolicy.MemberFacts(memberId = m.memberId, email = current, emailVerified = true),
                        settings = state,
                    ) shouldBe expected
                }
            }
        }
    })

private enum class InvitationConsentSwitchCase { ONLINE_ON, ONLINE_OFF }
