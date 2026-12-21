package network.lapis.cloud.shared.domain

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

/**
 * V1.9.380 -- group chats (part 1a, server only). The roles of one membership. There is exactly one [OWNER] per group; the service guarantees it.
 */
@Serializable
enum class ChatGroupRole { OWNER, MODERATOR, MEMBER }

/** Why a message was reported. */
@Serializable
enum class ChatGroupReportReason { SPAM, HARASSMENT, ILLEGAL, OTHER }

@Serializable
enum class ChatGroupMessageKind { TEXT, SYSTEM }

/**
 * What a system message reports. The server never stores or sends a sentence: the client builds the localized text from the code and the
 * [ChatGroupMessageDto.subjectDisplayName].
 */
@Serializable
enum class ChatGroupSystemEvent { CREATED, JOINED, LEFT, REMOVED, OWNER_TRANSFERRED }

/** What the caller sees of a message body. [body] is `null` unless the value is [VISIBLE] (and for SYSTEM messages, which have no text). */
@Serializable
enum class ChatGroupMessageVisibility { VISIBLE, RETRACTED, MODERATED, BLOCKED_BY_ME, ERASED }

/** Limits of the group chats. */
object GroupChatRules {
    const val MAX_MEMBERS = 100
    const val MAX_OWNED_ACTIVE_GROUPS = 10
    const val NAME_MAX = 100
    const val BODY_MAX = 10_000
    const val PAGE_MAX = 100

    /**
     * Open memberships of one person in not-dissolved groups, owned groups included ([MAX_OWNED_ACTIVE_GROUPS] of them at most).
     * listMyGroups never loads more.
     */
    const val MAX_ACTIVE_MEMBERSHIPS = 200
    const val DISSOLVED_RETENTION_DAYS = 30

    /** The unread counter stops here ("99+"). */
    const val UNREAD_CAP = 99
}

@Serializable
data class ChatGroupSummaryDto(
    val id: String,
    val name: String,
    val myRole: ChatGroupRole,
    val memberCount: Int,
    /** Capped at [GroupChatRules.UNREAD_CAP]. */
    val unreadCount: Int,
    val lastActivityAt: LocalDateTime,
    val muted: Boolean,
)

@Serializable
data class ChatGroupMemberDto(
    val memberId: String,
    val displayName: String,
    val role: ChatGroupRole,
    val joinedAt: LocalDateTime,
)

@Serializable
data class ChatGroupDetailDto(
    val id: String,
    val name: String,
    val myRole: ChatGroupRole,
    val createdAt: LocalDateTime,
    val muted: Boolean,
    val members: List<ChatGroupMemberDto>,
)

@Serializable
data class ChatGroupMessageDto(
    val id: String,
    val kind: ChatGroupMessageKind,
    val systemEvent: ChatGroupSystemEvent? = null,
    val subjectMemberId: String? = null,
    val subjectDisplayName: String? = null,
    val senderId: String? = null,
    val senderDisplayName: String? = null,
    val body: String? = null,
    val visibility: ChatGroupMessageVisibility = ChatGroupMessageVisibility.VISIBLE,
    val sentAt: LocalDateTime,
    val mine: Boolean = false,
)

/** One page, newest first. The next page is requested with [nextBeforeSentAt] and [nextBeforeId]; both `null` = no older message. */
@Serializable
data class ChatGroupMessagePageDto(
    val items: List<ChatGroupMessageDto>,
    val nextBeforeSentAt: LocalDateTime? = null,
    val nextBeforeId: String? = null,
)

@Serializable
data class ChatGroupInvitationDto(
    val id: String,
    val groupId: String,
    val groupName: String,
    val inviterDisplayName: String,
    val inviteeDisplayName: String,
    val createdAt: LocalDateTime,
)

/** An open report as the OWNER or a MODERATOR of the group sees it. The reporter is never named. */
@Serializable
data class ChatGroupReportDto(
    val id: String,
    val messageId: String,
    val reason: ChatGroupReportReason,
    val createdAt: LocalDateTime,
    val senderDisplayName: String,
    val body: String?,
    val visibility: ChatGroupMessageVisibility,
    /** True when the report was escalated to the board: read-only here, it cannot be resolved by the group owner or moderator. */
    val escalated: Boolean = false,
)

/**
 * An open report against a message of an OWNER or MODERATOR, as the board sees it: reason, time, sender and THE reported text only. No group
 * name, no reporter, no other message.
 */
@Serializable
data class ChatGroupEscalatedReportDto(
    val id: String,
    val reason: ChatGroupReportReason,
    val createdAt: LocalDateTime,
    val senderDisplayName: String,
    val body: String?,
    val visibility: ChatGroupMessageVisibility,
)
