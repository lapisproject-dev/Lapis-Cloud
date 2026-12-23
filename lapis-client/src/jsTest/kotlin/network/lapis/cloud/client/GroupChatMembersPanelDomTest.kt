package network.lapis.cloud.client

import io.kvision.panel.vPanel
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ChatGroupDetailDto
import network.lapis.cloud.shared.domain.ChatGroupInvitationDto
import network.lapis.cloud.shared.domain.ChatGroupMemberDto
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.DirectMessageRecipientDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.rpc.DirectMessageRecipientUnavailableException
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.events.Event
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class MembersRpc : GroupChatRpc by NoGroupChatRpcForList {
    val transfers = mutableListOf<String>()
    val removals = mutableListOf<String>()
    val roles = mutableListOf<Pair<String, ChatGroupRole>>()
    val withdrawn = mutableListOf<String>()
    val searches = mutableListOf<String>()
    val invited = mutableListOf<String>()
    var refuseInvitation = false

    override suspend fun searchMembers(query: String): List<DirectMessageRecipientDto> {
        searches += query
        return listOf(DirectMessageRecipientDto("p-new", "Neu Person", hasConversation = false))
    }

    override suspend fun inviteToGroup(
        groupId: String,
        inviteeId: String,
    ): ChatGroupInvitationDto {
        if (refuseInvitation) throw DirectMessageRecipientUnavailableException()
        invited += inviteeId
        return ChatGroupInvitationDto("i2", groupId, "Vorstand", "Dana Keller", "Neu Person", LocalDateTime(2026, 12, 1, 8, 0))
    }

    override suspend fun transferGroupOwnership(
        groupId: String,
        memberId: String,
    ) {
        transfers += memberId
    }

    override suspend fun removeGroupMember(
        groupId: String,
        memberId: String,
    ) {
        removals += memberId
    }

    override suspend fun setGroupMemberRole(
        groupId: String,
        memberId: String,
        role: ChatGroupRole,
    ) {
        roles += memberId to role
    }

    override suspend fun withdrawGroupInvitation(invitationId: String) {
        withdrawn += invitationId
    }
}

/** V1.9.382 -- the members panel: the actions follow the caller's role, a handover and a removal ask first, an invitation can be withdrawn. */
class GroupChatMembersPanelDomTest {
    private val at = LocalDateTime(2026, 12, 1, 8, 0)

    private fun detail(me: ChatGroupRole) =
        ChatGroupDetailDto(
            id = "g1",
            name = "Vorstand",
            myRole = me,
            createdAt = at,
            muted = false,
            members =
                listOf(
                    ChatGroupMemberDto("member-1", "Dana Keller", me, at),
                    ChatGroupMemberDto("m2", "Ole Voss", ChatGroupRole.MEMBER, at),
                ),
        )

    private fun withPanel(
        id: String,
        me: ChatGroupRole,
        rpc: MembersRpc,
        reloads: () -> Unit = {},
        block: suspend (() -> org.w3c.dom.HTMLElement) -> Unit,
    ): Promise<Unit> =
        formTest {
            AppState.setSession(
                SessionInfoDto(
                    memberId = "member-1",
                    displayName = "Dana Keller",
                    role = AccountRole.MEMBER,
                    status = MemberStatus.ACTIVE,
                    expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
                    groupChatEnabled = true,
                ),
            )
            val invitation = ChatGroupInvitationDto("i1", "g1", "Vorstand", "Dana Keller", "Eva Lenz", at)
            mountedForm(id) { root, element ->
                root.vPanel { groupMembersPanel(detail(me), listOf(invitation), rpc, reloads) }
                block(element)
            }
        }

    @Test
    fun theOwner_handsOverTheLeadership_onlyAfterTheInlineConfirmation(): Promise<Unit> {
        val rpc = MembersRpc()
        var reloads = 0
        return withPanel("gm-transfer", ChatGroupRole.OWNER, rpc, { reloads++ }) { el ->
            el().buttonNamed("Leitung übergeben").click()
            awaitUntil("question") { el().textContent.orEmpty().contains("Möchten Sie diese Änderung wirklich durchführen?") }
            assertTrue(rpc.transfers.isEmpty(), "nothing is sent before the confirmation")
            el().buttonNamed("Abbrechen").click()
            assertTrue(!el().textContent.orEmpty().contains("Möchten Sie diese Änderung"), "cancel closes the question")
            el().buttonNamed("Leitung übergeben").click()
            awaitUntil("question again") { el().textContent.orEmpty().contains("Möchten Sie diese Änderung wirklich durchführen?") }
            el().allOf("button").last { it.textContent?.trim() == "Leitung übergeben" }.click()
            awaitUntil("handed over") { rpc.transfers.isNotEmpty() }
            assertEquals(listOf("m2"), rpc.transfers)
            awaitUntil("reloaded") { reloads > 0 }
        }
    }

    @Test
    fun theOwner_givesModeration_andRemovesAMember_afterAsking(): Promise<Unit> {
        val rpc = MembersRpc()
        return withPanel("gm-role", ChatGroupRole.OWNER, rpc) { el ->
            el().buttonNamed("Moderation geben").click()
            awaitUntil("role set") { rpc.roles.isNotEmpty() }
            assertEquals(listOf("m2" to ChatGroupRole.MODERATOR), rpc.roles)
            el().buttonNamed("Entfernen").click()
            awaitUntil("question") { el().textContent.orEmpty().contains("Möchten Sie diese Änderung wirklich durchführen?") }
            assertTrue(rpc.removals.isEmpty())
            el().allOf("button").last { it.textContent?.trim() == "Entfernen" }.click()
            awaitUntil("removed") { rpc.removals.isNotEmpty() }
            assertEquals(listOf("m2"), rpc.removals)
        }
    }

    @Test
    fun aModerator_cannotHandOver_butSeesAndWithdrawsOpenInvitations(): Promise<Unit> {
        val rpc = MembersRpc()
        return withPanel("gm-mod", ChatGroupRole.MODERATOR, rpc) { el ->
            assertTrue(el().allOf("button").none { it.textContent?.trim() == "Leitung übergeben" })
            assertTrue(el().textContent.orEmpty().contains("Eva Lenz"))
            el().buttonNamed("Zurückziehen").click()
            awaitUntil("withdrawn") { rpc.withdrawn.isNotEmpty() }
            assertEquals(listOf("i1"), rpc.withdrawn)
        }
    }

    @Test
    fun aPlainMember_getsNoActionsAndNoInvitations(): Promise<Unit> {
        val rpc = MembersRpc()
        return withPanel("gm-plain", ChatGroupRole.MEMBER, rpc) { el ->
            assertTrue(el().textContent.orEmpty().contains("Ole Voss"))
            assertTrue(!el().textContent.orEmpty().contains("Offene Einladungen"))
            assertEquals(0, el().allOf("button").size)
        }
    }

    private fun org.w3c.dom.HTMLElement.search(text: String) {
        val input = controlOf("Name des Mitglieds") as HTMLInputElement
        input.value = text
        input.dispatchEvent(Event("input"))
    }

    @Test
    fun theLeadership_invitesAFoundPerson_andThenReloads(): Promise<Unit> {
        val rpc = MembersRpc()
        var reloads = 0
        return withPanel("gm-invite", ChatGroupRole.OWNER, rpc, { reloads++ }) { el ->
            el().search("Ne")
            kotlinx.coroutines.delay((RECIPIENT_SEARCH_DEBOUNCE_MS + 250).toLong())
            assertTrue(rpc.searches.isEmpty(), "below three characters nothing is searched")
            el().search("Neu")
            awaitUntil("hit") { el().allOf("button").any { it.textContent.orEmpty().contains("Neu Person") } }
            assertEquals(listOf("Neu"), rpc.searches)
            el().allOf("button").first { it.textContent.orEmpty().contains("Neu Person") }.click()
            awaitUntil("invited") { rpc.invited.isNotEmpty() }
            assertEquals(listOf("p-new"), rpc.invited)
            awaitUntil("reloaded") { reloads > 0 }
        }
    }

    @Test
    fun aRefusedInvitation_showsTheOneFixedSentence_andDoesNotReload(): Promise<Unit> {
        val rpc = MembersRpc().also { it.refuseInvitation = true }
        var reloads = 0
        return withPanel("gm-refused", ChatGroupRole.MODERATOR, rpc, { reloads++ }) { el ->
            el().search("Neu")
            awaitUntil("hit") { el().allOf("button").any { it.textContent.orEmpty().contains("Neu Person") } }
            el().allOf("button").first { it.textContent.orEmpty().contains("Neu Person") }.click()
            awaitUntil("refusal") { el().textContent.orEmpty().contains("Diese Person kann nicht eingeladen werden.") }
            assertTrue(rpc.invited.isEmpty())
            assertEquals(0, reloads)
        }
    }
}
