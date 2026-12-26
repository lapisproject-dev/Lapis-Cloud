package network.lapis.cloud.shared.domain

import kotlinx.serialization.Serializable

/** V1.9.396 -- what a notification is about. [MESSAGES] exists only for push (a message is never sent by mail). */
@Serializable
enum class NotificationCategory { MESSAGES, DECISIONS, APPOINTMENTS }

@Serializable
enum class NotificationChannel { MAIL, PUSH }

/** `mail = null`: there is no such channel for this category (not "off"). */
@Serializable
data class NotificationSettingRowDto(
    val category: NotificationCategory,
    val mail: Boolean?,
    val push: Boolean,
)

@Serializable
data class NotificationSettingsDto(
    val rows: List<NotificationSettingRowDto>,
    /** `false` for callers who are no organization members: they never get decision notices and see no such row. */
    val decisionsVisible: Boolean,
)

@Serializable
data class NotificationSettingInput(
    val category: NotificationCategory,
    val channel: NotificationChannel,
    val enabled: Boolean,
)

@Serializable
enum class MeetingRsvpAnswer { YES, NO, MAYBE }

/** Counters only; [expectedQuorumReached] is `null` when the meeting has no quorum rule. */
@Serializable
data class MeetingRsvpSummaryDto(
    val yes: Int,
    val no: Int,
    val maybe: Int,
    val noAnswer: Int,
    val expectedQuorumReached: Boolean? = null,
)

@Serializable
data class MeetingRsvpDto(
    val own: MeetingRsvpAnswer? = null,
    /** `true` iff the caller belongs to the audience of the meeting and the meeting can still be answered. */
    val canAnswer: Boolean = false,
    /** Only for the meeting leadership, otherwise `null`. */
    val summary: MeetingRsvpSummaryDto? = null,
)
