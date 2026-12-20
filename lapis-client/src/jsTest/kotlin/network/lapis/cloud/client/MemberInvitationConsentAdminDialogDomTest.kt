package network.lapis.cloud.client

import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.InvitationConsentGap
import network.lapis.cloud.shared.domain.MemberAdminRowDto
import network.lapis.cloud.shared.domain.MemberInvitationConsentAdminDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.RecordWrittenInvitationConsentInput
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class FakeConsentAdminApi(
    var data: MemberInvitationConsentAdminDto,
) : MemberInvitationConsentAdminApi {
    val records = mutableListOf<RecordWrittenInvitationConsentInput>()

    override suspend fun load(memberId: String) = data

    override suspend fun record(input: RecordWrittenInvitationConsentInput): MemberInvitationConsentAdminDto {
        records += input
        return data
    }

    override suspend fun revoke(memberId: String) = data
}

/** V1.9.378 -- the board dialog for a member's consent. */
class MemberInvitationConsentAdminDialogDomTest {
    private val row =
        MemberAdminRowDto(
            id = "member-2",
            displayName = "Erik Weber",
            email = "erik@example.org",
            status = MemberStatus.ACTIVE,
            joinedAt = LocalDate(2026, 1, 1),
            role = AccountRole.MEMBER,
        )

    private fun dto(protectedTarget: Boolean = false) =
        MemberInvitationConsentAdminDto(
            memberId = "member-2",
            currentAddress = if (protectedTarget) null else "erik@example.org",
            gap = if (protectedTarget) null else InvitationConsentGap.NONE,
            history = emptyList(),
            protectedTarget = protectedTarget,
        )

    private fun HTMLElement.hasText(fragment: String) = textContent.orEmpty().contains(fragment)

    @Test
    fun aWrittenConsent_isRecordedWithTheCurrentAddressPrefilled(): Promise<Unit> {
        val api = FakeConsentAdminApi(dto())
        return formTest {
            mountedForm("consent-admin-record") { _, _ ->
                openMemberInvitationConsentAdminDialog(row, api, today = { LocalDate(2026, 10, 1) }, toastSuccess = {})
                awaitModalShown("the dialog")
                awaitUntil("form") { lastOpenModal().hasText("Schriftliche Einwilligung erfassen") }
                assertTrue(lastOpenModal().hasText("Noch keine Einwilligung erfasst."))
                lastOpenModal().typeInto("Aktenzeichen (optional)", " Akte 9 ")
                lastOpenModal().buttonNamed("Einwilligung erfassen").click()
                awaitUntil("record call") { api.records.isNotEmpty() }
                val input = api.records.single()
                assertEquals("erik@example.org", input.address)
                assertEquals(LocalDate(2026, 10, 1), input.grantedOn)
                assertEquals("Akte 9", input.reference)
            }
        }
    }

    @Test
    fun aProtectedTarget_showsNoDataAndNoForm(): Promise<Unit> {
        val api = FakeConsentAdminApi(dto(protectedTarget = true))
        return formTest {
            mountedForm("consent-admin-protected") { _, _ ->
                openMemberInvitationConsentAdminDialog(row, api, toastSuccess = {})
                awaitModalShown("the dialog")
                awaitUntil("notice") { lastOpenModal().hasText("sind geschützt") }
                assertTrue(lastOpenModal().allOf("input").isEmpty())
            }
        }
    }
}
