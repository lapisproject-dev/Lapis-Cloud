package network.lapis.cloud.client

import io.kvision.panel.vPanel
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ChatGroupInvitationDto
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.ChatGroupSummaryDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.SessionInfoDto
import kotlin.js.Promise
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeGroupChatRpcForList(
    var groups: List<ChatGroupSummaryDto> = emptyList(),
    var invitations: List<ChatGroupInvitationDto> = emptyList(),
) : GroupChatRpc by NoGroupChatRpcForList {
    val declined = mutableListOf<String>()

    override suspend fun listMyGroups() = groups

    override suspend fun listMyGroupInvitations() = invitations

    override suspend fun declineGroupInvitation(invitationId: String) {
        declined += invitationId
        invitations = invitations.filterNot { it.id == invitationId }
    }
}

/** Every call a test does not expect fails loudly. */
internal object NoGroupChatRpcForList : GroupChatRpc {
    private fun no(): Nothing = error("unexpected group chat rpc call")

    override suspend fun createGroup(name: String) = no()

    override suspend fun listMyGroups() = no()

    override suspend fun getGroup(groupId: String) = no()

    override suspend fun listGroupMessages(
        groupId: String,
        beforeSentAt: LocalDateTime?,
        beforeId: String?,
        limit: Int,
    ) = no()

    override suspend fun sendGroupMessage(
        groupId: String,
        body: String,
    ) = no()

    override suspend fun markGroupRead(
        groupId: String,
        upToMessageId: String,
    ) = no()

    override suspend fun retractOwnGroupMessage(
        groupId: String,
        messageId: String,
    ) = no()

    override suspend fun inviteToGroup(
        groupId: String,
        inviteeId: String,
    ) = no()

    override suspend fun withdrawGroupInvitation(invitationId: String) = no()

    override suspend fun listMyGroupInvitations() = no()

    override suspend fun listGroupPendingInvitations(groupId: String) = no()

    override suspend fun acceptGroupInvitation(invitationId: String) = no()

    override suspend fun declineGroupInvitation(invitationId: String) = no()

    override suspend fun leaveGroup(groupId: String) = no()

    override suspend fun dissolveGroup(groupId: String) = no()

    override suspend fun setGroupMemberRole(
        groupId: String,
        memberId: String,
        role: ChatGroupRole,
    ) = no()

    override suspend fun transferGroupOwnership(
        groupId: String,
        memberId: String,
    ) = no()

    override suspend fun removeGroupMember(
        groupId: String,
        memberId: String,
    ) = no()

    override suspend fun hideGroupMessage(
        groupId: String,
        messageId: String,
    ) = no()

    override suspend fun reportGroupMessage(
        groupId: String,
        messageId: String,
        reason: network.lapis.cloud.shared.domain.ChatGroupReportReason,
    ) = no()

    override suspend fun listGroupReports(groupId: String) = no()

    override suspend fun resolveGroupReport(
        groupId: String,
        reportId: String,
    ) = no()

    override suspend fun listEscalatedGroupReports() = no()

    override suspend fun resolveEscalatedGroupReport(reportId: String) = no()

    override suspend fun searchMembers(query: String) = no()

    override suspend fun blockSender(memberId: String) = no()
}

private fun group(
    id: String,
    name: String,
    unread: Int = 0,
    minute: Int = 0,
) = ChatGroupSummaryDto(id, name, ChatGroupRole.MEMBER, 4, unread, LocalDateTime(2026, 12, 1, 9, minute), false)

/** V1.9.382 -- the group block of the Nachrichten page: rows, type marker, unread badge, invitations, hostile names. */
class GroupChatListDomTest {
    @AfterTest
    fun reset() {
        UnreadMessages.resetForTest()
        MessagingEvents.resetForTest()
    }

    private fun session() =
        SessionInfoDto(
            memberId = "member-1",
            displayName = "Dana Keller",
            role = AccountRole.MEMBER,
            status = MemberStatus.ACTIVE,
            expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
            groupChatEnabled = true,
        )

    private fun withSection(
        id: String,
        rpc: GroupChatRpc,
        opened: MutableList<String> = mutableListOf(),
        block: suspend (() -> org.w3c.dom.HTMLElement) -> Unit,
    ): Promise<Unit> =
        formTest {
            AppState.setSession(session())
            UnreadMessages.rpc = UnreadCountRpc { 0 }
            mountedForm(id) { root, element ->
                root.vPanel { groupChatSection(rpc) { groupId, _ -> opened += groupId } }
                block(element)
            }
        }

    @Test
    fun rows_showNameMemberCountTypeAndUnread_newestFirst(): Promise<Unit> =
        withSection(
            "gl-rows",
            FakeGroupChatRpcForList(groups = listOf(group("g1", "Alt", minute = 1), group("g2", "Neu", unread = 120, minute = 30))),
        ) { el ->
            awaitUntil("rows") { el().textContent.orEmpty().contains("Neu") }
            val text = el().textContent.orEmpty()
            assertTrue(text.indexOf("Neu") < text.indexOf("Alt"), "newest activity first")
            assertTrue(text.contains("99+ neu"))
            assertTrue(text.contains("Mitglieder: 4"))
            assertEquals(2, el().allOf("i.fa-comments").size)
            assertTrue(el().allOf("i.fa-comments").all { it.getAttribute("aria-hidden") == "true" })
            assertEquals(2, el().allOf("span").count { it.textContent?.trim() == "Gruppenchat" }, "the word is visible next to the icon")
        }

    @Test
    fun aClickOnARow_opensThatGroup(): Promise<Unit> {
        val opened = mutableListOf<String>()
        return withSection("gl-open", FakeGroupChatRpcForList(groups = listOf(group("g1", "Vorstand intern"))), opened) { el ->
            awaitUntil("row") { el().textContent.orEmpty().contains("Vorstand intern") }
            el().buttonNamed("Vorstand intern").click()
            assertEquals(listOf("g1"), opened)
        }
    }

    @Test
    fun noGroupsAndNoInvitations_saysSo(): Promise<Unit> =
        withSection("gl-empty", FakeGroupChatRpcForList()) { el ->
            awaitUntil("empty") { el().textContent.orEmpty().contains("Sie sind noch in keinem Gruppenchat.") }
        }

    @Test
    fun hostileGroupName_isShownAsText_neverAsMarkup(): Promise<Unit> =
        withSection("gl-xss", FakeGroupChatRpcForList(groups = listOf(group("g1", "<img src=x onerror=alert(1)>")))) { el ->
            awaitUntil("row") { el().textContent.orEmpty().contains("img src") }
            assertEquals(0, el().allOf("img").size)
        }

    @Test
    fun invitations_showInviterAndGroup_declineRemovesThem(): Promise<Unit> {
        val rpc =
            FakeGroupChatRpcForList(
                invitations =
                    listOf(
                        ChatGroupInvitationDto("i1", "g9", "Kochgruppe", "Ole Voss", "Dana Keller", LocalDateTime(2026, 12, 1, 8, 0)),
                    ),
            )
        return withSection("gl-inv", rpc) { el ->
            awaitUntil("invitation") { el().textContent.orEmpty().contains("Einladungen (1)") }
            val text = el().textContent.orEmpty()
            assertTrue(text.contains("Kochgruppe") && text.contains("Eingeladen von Ole Voss"))
            el().buttonNamed("Ablehnen").click()
            awaitUntil("declined") { !el().textContent.orEmpty().contains("Einladungen (1)") }
            assertEquals(listOf("i1"), rpc.declined)
            assertFalse(el().textContent.orEmpty().contains("Kochgruppe"))
        }
    }
}
