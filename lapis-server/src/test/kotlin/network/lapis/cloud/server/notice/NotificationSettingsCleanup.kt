package network.lapis.cloud.server.notice

import kotlin.uuid.Uuid

/** Test cleanup: removes the own notification settings of the fixture members (the shared H2 database outlives a spec). */
internal object NotificationSettingsCleanup {
    fun delete(memberIds: List<Uuid>) = memberIds.forEach { NotificationSettings.deleteForMemberInTx(it) }
}
