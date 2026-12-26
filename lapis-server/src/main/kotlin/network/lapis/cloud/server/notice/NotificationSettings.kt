package network.lapis.cloud.server.notice

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.MemberNotificationSettingTable
import network.lapis.cloud.shared.domain.NotificationCategory
import network.lapis.cloud.shared.domain.NotificationChannel
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/**
 * V1.9.396 -- the ONLY writer of `member_notification_setting` (a tripwire test enforces it). A missing row means "on". Every function runs
 * inside the caller's `transaction {}`.
 */
internal object NotificationSettings {
    fun isEnabled(
        memberId: Uuid,
        category: NotificationCategory,
        channel: NotificationChannel,
    ): Boolean =
        MemberNotificationSettingTable
            .select(MemberNotificationSettingTable.enabled)
            .where { key(memberId = memberId, category = category, channel = channel) }
            .singleOrNull()
            ?.get(MemberNotificationSettingTable.enabled) ?: true

    /** The stored rows of [memberId]; absent combinations are "on". */
    fun stored(memberId: Uuid): Map<Pair<NotificationCategory, NotificationChannel>, Boolean> =
        MemberNotificationSettingTable
            .selectAll()
            .where { MemberNotificationSettingTable.memberId eq memberId }
            .associate {
                (
                    NotificationCategory.valueOf(it[MemberNotificationSettingTable.category]) to
                        NotificationChannel.valueOf(it[MemberNotificationSettingTable.channel])
                ) to it[MemberNotificationSettingTable.enabled]
            }

    /** The categories whose push the member has switched OFF. */
    fun pushDisabledCategories(memberIds: Collection<Uuid>): Map<Uuid, Set<NotificationCategory>> =
        memberIds
            .distinct()
            .chunked(CHUNK)
            .flatMap { chunk ->
                MemberNotificationSettingTable
                    .selectAll()
                    .where {
                        (MemberNotificationSettingTable.memberId inList chunk) and
                            (MemberNotificationSettingTable.channel eq NotificationChannel.PUSH.name) and
                            (MemberNotificationSettingTable.enabled eq false)
                    }.map {
                        it[MemberNotificationSettingTable.memberId] to
                            NotificationCategory.valueOf(it[MemberNotificationSettingTable.category])
                    }
            }.groupBy(keySelector = { it.first }, valueTransform = { it.second })
            .mapValues { it.value.toSet() }

    fun setInTx(
        memberId: Uuid,
        category: NotificationCategory,
        channel: NotificationChannel,
        enabled: Boolean,
        now: LocalDateTime,
    ) {
        val predicate = key(memberId = memberId, category = category, channel = channel)
        val updated =
            MemberNotificationSettingTable.update({ predicate }) {
                it[MemberNotificationSettingTable.enabled] = enabled
                it[updatedAt] = now
            }
        if (updated > 0) return
        MemberNotificationSettingTable.insert {
            it[MemberNotificationSettingTable.memberId] = memberId
            it[MemberNotificationSettingTable.category] = category.name
            it[MemberNotificationSettingTable.channel] = channel.name
            it[MemberNotificationSettingTable.enabled] = enabled
            it[updatedAt] = now
        }
    }

    fun deleteForMemberInTx(memberId: Uuid): Int =
        MemberNotificationSettingTable.deleteWhere { MemberNotificationSettingTable.memberId eq memberId }

    private const val CHUNK = 500

    private fun key(
        memberId: Uuid,
        category: NotificationCategory,
        channel: NotificationChannel,
    ) = (MemberNotificationSettingTable.memberId eq memberId) and
        (MemberNotificationSettingTable.category eq category.name) and
        (MemberNotificationSettingTable.channel eq channel.name)
}
