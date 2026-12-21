package network.lapis.cloud.server.groupchat

import io.kotest.matchers.types.shouldBeInstanceOf
import network.lapis.cloud.server.db.generated.DirectMessageBlockTable
import network.lapis.cloud.server.db.generated.DirectMessageTable
import network.lapis.cloud.server.db.generated.MemberFinderBlockTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.rpc.CommitteeSeatFixture
import network.lapis.cloud.server.rpc.GroupChatService
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.rpc.ServiceCaller
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ChatGroupMessageDto
import network.lapis.cloud.shared.domain.ChatGroupMessagePageDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.GroupChatInvitationUnavailableException
import network.lapis.cloud.shared.rpc.GroupChatUnavailableException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/** Members and groups of one group chat spec; [cleanUp] removes every group the spec created and then the members. */
internal class GroupChatFixture {
    val members = CommitteeSeatFixture()
    val groups = mutableListOf<Uuid>()

    fun member(
        status: MemberStatus = MemberStatus.ACTIVE,
        role: AccountRole? = AccountRole.MEMBER,
        discoverable: Boolean = true,
        displayName: String = "Chat Person",
    ): Uuid {
        val id = members.member(status = status, role = role, displayName = displayName)
        if (!discoverable) transaction { MemberTable.update({ MemberTable.id eq id }) { it[dmDiscoverable] = false } }
        return id
    }

    fun setEnabled(enabled: Boolean) {
        transaction {
            OrganizationSettingsTable.update(
                { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID },
            ) { it[groupChatEnabled] = enabled }
        }
    }

    fun setStatus(
        member: Uuid,
        status: MemberStatus,
    ) {
        transaction { MemberTable.update({ MemberTable.id eq member }) { it[MemberTable.status] = status } }
    }

    fun cleanUp() {
        setEnabled(false)
        transaction {
            groups.distinct().forEach { GroupChatStore.purgeGroup(it) }
            val ids = members.memberIds
            DirectMessageBlockTable.deleteWhere { (blockerMemberId inList ids) or (blockedMemberId inList ids) }
            MemberFinderBlockTable.deleteWhere { (blockerMemberId inList ids) or (blockedMemberId inList ids) }
            DirectMessageTable.deleteWhere { (senderId inList ids) or (recipientId inList ids) }
        }
        members.cleanUp()
    }
}

internal suspend fun <T> ServiceCaller.asMember(
    who: Uuid,
    limiter: GroupChatRateLimiter,
    action: suspend (GroupChatService) -> T,
): Result<T> = call(caller = who) { action(GroupChatService(call = it, rateLimiter = limiter)) }

internal inline fun <reified E : Throwable> Result<*>.shouldFailWith(): E = exceptionOrNull().shouldBeInstanceOf<E>()

internal fun Result<*>.shouldBeUnavailable() = shouldFailWith<GroupChatUnavailableException>()

internal fun Result<*>.shouldBeInvitationUnavailable() = shouldFailWith<GroupChatInvitationUnavailableException>()

internal fun ChatGroupMessagePageDto.texts(): List<String?> = items.filter { it.kind.name == "TEXT" }.map { it.body }

internal fun List<ChatGroupMessageDto>.events(): List<String> = mapNotNull { it.systemEvent?.name }
