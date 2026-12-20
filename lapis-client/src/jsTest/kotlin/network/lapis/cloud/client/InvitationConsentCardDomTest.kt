package network.lapis.cloud.client

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.InvitationConsentEntryDto
import network.lapis.cloud.shared.domain.InvitationConsentEvidence
import network.lapis.cloud.shared.domain.InvitationConsentGap
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.OwnInvitationConsentDto
import network.lapis.cloud.shared.domain.SessionInfoDto
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun consentState(
    required: Boolean = true,
    onlineAccepted: Boolean = true,
    verified: Boolean = true,
    active: InvitationConsentEntryDto? = null,
    gap: InvitationConsentGap? = InvitationConsentGap.NONE,
) = OwnInvitationConsentDto(
    consentRequired = required,
    onlineAccepted = onlineAccepted,
    currentAddress = "dana@example.org",
    addressVerified = verified,
    active = active,
    gap = gap,
)

private val ACTIVE_CONSENT =
    InvitationConsentEntryDto(
        id = "c-1",
        address = "dana@example.org",
        evidence = InvitationConsentEvidence.SELF_ONLINE,
        grantedOn = LocalDate(2026, 3, 5),
        reference = null,
        recordedAt = LocalDateTime(2026, 3, 5, 10, 0),
        recordedByName = "Dana Keller",
        revokedAt = null,
        revokedByName = null,
        revocationEvidence = null,
    )

private class FakeConsentApi(
    var state: OwnInvitationConsentDto,
) : InvitationConsentApi {
    var grants = 0
    var revokes = 0

    override suspend fun own() = state

    override suspend fun grant(): OwnInvitationConsentDto {
        grants++
        state = consentState(active = ACTIVE_CONSENT, gap = null)
        return state
    }

    override suspend fun revoke(): OwnInvitationConsentDto {
        revokes++
        state = consentState(gap = InvitationConsentGap.REVOKED)
        return state
    }
}

/** V1.9.378 -- the consent card on "Meine Daten", in a real mounted KVision root, against a fake API. */
class InvitationConsentCardDomTest {
    private val session =
        SessionInfoDto(
            memberId = "member-1",
            displayName = "Dana Keller",
            role = AccountRole.MEMBER,
            status = MemberStatus.ACTIVE,
            expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
        )

    private fun HTMLElement.hasText(fragment: String) = textContent.orEmpty().contains(fragment)

    private fun HTMLElement.hasButton(name: String) = allOf("button").any { it.textContent?.trim() == name }

    private inline fun withCard(
        api: FakeConsentApi,
        id: String,
        crossinline block: suspend (() -> HTMLElement) -> Unit,
    ): Promise<Unit> =
        formTest {
            AppState.setSession(session)
            mountedForm(id) { root, element ->
                renderInvitationConsentSection(root, api, {})
                awaitUntil("card rendered") { element().hasText("Einwilligung in E-Mail-Einladungen") }
                block(element)
            }
        }

    @Test
    fun consentCanBeGiven_andTheNewStateIsShown(): Promise<Unit> {
        val api = FakeConsentApi(consentState())
        return withCard(api, "ic-grant") { el ->
            assertTrue(el().hasText("Es liegt keine Einwilligung vor."))
            el().buttonNamed("Einwilligen").click()
            awaitUntil("granted and reloaded") { el().hasText("Ihre Einwilligung ist gültig.") }
            assertEquals(1, api.grants)
            assertTrue(el().hasText("dana@example.org"))
            assertFalse(el().hasButton("Einwilligen"))
        }
    }

    @Test
    fun noGrantButton_whileOnlineConsentsAreNotAccepted(): Promise<Unit> =
        withCard(FakeConsentApi(consentState(onlineAccepted = false)), "ic-offline") { el ->
            assertFalse(el().hasButton("Einwilligen"))
            assertTrue(el().hasText("schriftlich in der Geschäftsstelle"))
        }

    @Test
    fun noGrantButton_forAnUnverifiedAddress(): Promise<Unit> =
        withCard(FakeConsentApi(consentState(verified = false)), "ic-unverified") { el ->
            assertFalse(el().hasButton("Einwilligen"))
            assertTrue(el().hasText("bestätigen Sie zuerst"))
        }

    @Test
    fun withoutARequirement_thereIsNothingToGive_butAnActiveConsentCanStillBeRevoked(): Promise<Unit> =
        withCard(FakeConsentApi(consentState(required = false, active = ACTIVE_CONSENT, gap = null)), "ic-optional") { el ->
            assertTrue(el().hasText("verlangt derzeit keine Einwilligung"))
            assertFalse(el().hasButton("Einwilligen"))
            assertTrue(el().hasButton("Einwilligung widerrufen"))
        }

    @Test
    fun revoking_asksFirst(): Promise<Unit> {
        val api = FakeConsentApi(consentState(active = ACTIVE_CONSENT, gap = null))
        return withCard(api, "ic-revoke") { el ->
            el().buttonNamed("Einwilligung widerrufen").click()
            awaitModalShown("the confirmation")
            assertEquals(0, api.revokes)
            lastOpenModal().buttonNamed("Widerrufen").click()
            awaitUntil("revoked") { el().hasText("Die Einwilligung wurde widerrufen.") }
            assertEquals(1, api.revokes)
        }
    }
}
