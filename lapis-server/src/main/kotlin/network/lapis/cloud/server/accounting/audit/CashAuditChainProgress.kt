package network.lapis.cloud.server.accounting.audit

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * V1.9.400 -- how far the chain check of a grant got, so that a client cannot skip windows with an invented cursor. One instance per
 * process; a lost entry (restart) only means the check starts again at the beginning.
 */
internal class CashAuditChainProgress {
    private val cursors = ConcurrentHashMap<Uuid, Long>()

    fun matches(
        grantId: Uuid,
        cursor: Long,
    ): Boolean = cursors[grantId] == cursor

    fun remember(
        grantId: Uuid,
        cursor: Long,
    ) {
        cursors[grantId] = cursor
    }

    fun forget(grantId: Uuid) {
        cursors.remove(grantId)
    }
}
