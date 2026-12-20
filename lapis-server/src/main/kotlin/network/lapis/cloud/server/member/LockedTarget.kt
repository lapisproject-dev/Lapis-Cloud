package network.lapis.cloud.server.member

import network.lapis.cloud.server.db.forMemberUpdate
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.PeerDecision
import network.lapis.cloud.server.security.PeerGuard
import network.lapis.cloud.shared.domain.PeerAction
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

internal class LockedTarget(
    val row: ResultRow,
    val notifyTargetAdmin: Boolean,
)

/**
 * Welle V1.9.121, extracted in V1.9.378 -- locks the target's member row (`forMemberUpdate`) and, for another person's data, takes the peer
 * decision under the member and account locks (BOARD never writes an ADMIN's data, an ADMIN writing another ADMIN's data is allowed and the
 * target is told). Must run inside the caller's transaction, which must be wrapped in `peerGuarded`.
 */
internal fun lockMemberForProtectedWrite(
    current: CurrentMember,
    targetId: Uuid,
    memberIdText: String,
    mailConfigured: Boolean,
): LockedTarget {
    val row =
        MemberTable
            .selectAll()
            .where { MemberTable.id eq targetId }
            .forMemberUpdate()
            .singleOrNull() ?: throw NotFoundException("Member $memberIdText not found")
    var notify = false
    if (targetId != current.memberId) {
        val facts = PeerGuard.lockFactsAfterMemberLock(targetId = targetId, memberRow = row, requesterId = current.memberId)
        val decision =
            PeerGuard.decideLocked(
                actor = current,
                targetId = targetId,
                action = PeerAction.WRITE_PROTECTED_DATA,
                mailConfigured = mailConfigured,
                facts = facts,
            )
        notify = (decision as? PeerDecision.Allow)?.notifyTarget == true
    }
    return LockedTarget(row = row, notifyTargetAdmin = notify)
}
