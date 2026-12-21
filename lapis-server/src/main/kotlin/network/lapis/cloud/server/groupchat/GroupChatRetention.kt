package network.lapis.cloud.server.groupchat

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.GroupChatRules
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.temporal.ChronoUnit

private val logger = KotlinLogging.logger {}

/**
 * V1.9.380 -- deletes a dissolved group for good once it has been dissolved for [GroupChatRules.DISSOLVED_RETENTION_DAYS] days: reports, memberships,
 * invitations, messages, the group (children first). Runs independent of the instance switch (a deletion duty must not wait for it). One OWN
 * transaction per group, so a problem with one group never blocks the others; the group row is locked first.
 */
internal object GroupChatRetention {
    /** Purges up to [batch] due groups; returns how many were purged. */
    fun purgeDue(
        now: LocalDateTime,
        batch: Int = 50,
    ): Int {
        val cutoff =
            now
                .toJavaLocalDateTime()
                .minus(
                    GroupChatRules.DISSOLVED_RETENTION_DAYS.toLong(),
                    ChronoUnit.DAYS,
                ).toKotlinLocalDateTime()
        val due = transaction { GroupChatStore.groupIdsDissolvedBefore(cutoff = cutoff, limit = batch) }
        var purged = 0
        for (groupId in due) {
            runCatching {
                transaction {
                    val group = GroupChatStore.lockGroup(groupId) ?: return@transaction
                    val dissolvedAt = group.dissolvedAt ?: return@transaction
                    if (dissolvedAt >= cutoff) return@transaction
                    val messages = GroupChatStore.purgeGroup(groupId)
                    GroupChatAudit.record(
                        actorMemberId = null,
                        groupId = groupId,
                        action = AuditAction.VOID,
                        snapshot = "{\"purged\":true,\"messageCount\":$messages}",
                        now = now,
                    )
                    purged++
                }
            }.onFailure { e -> logger.error(e) { "group chat retention: purging one group failed" } }
        }
        return purged
    }
}
