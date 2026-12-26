package network.lapis.cloud.server.governance.deadline

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import kotlin.uuid.Uuid

/** V1.9.396 -- who closes a decision: a member (rights are checked) or the deadline (no rights, audit with no actor). */
internal sealed interface DecisionCloseActor {
    data class Member(
        val current: CurrentMember,
    ) : DecisionCloseActor

    data object Deadline : DecisionCloseActor
}

/** Audit entry of an automatic close. LAST lock-taking step of its transaction (see [AuditLogRecorder]). Ids and instants only. */
internal fun auditAutoClosed(
    kind: DecisionKind,
    refId: Uuid,
    closesAt: LocalDateTime?,
) {
    AuditLogRecorder.record(
        actorMemberId = null,
        actorRole = null,
        entityType = AuditEntityType.DECISION,
        entityId = refId,
        action = AuditAction.AUTO_CLOSED,
        after = "{\"decisionKind\":\"${kind.name}\",\"closesAt\":\"$closesAt\"}",
    )
}

/** Audit entry of a changed deadline. LAST lock-taking step of its transaction. Never a title. */
internal fun auditDeadlineChanged(
    kind: DecisionKind,
    refId: Uuid,
    before: LocalDateTime?,
    after: LocalDateTime?,
    actor: CurrentMember,
) {
    fun json(value: LocalDateTime?) = "{\"decisionKind\":\"${kind.name}\",\"closesAt\":${value?.let { "\"$it\"" }}}"
    AuditLogRecorder.record(
        actorMemberId = actor.memberId,
        actorRole = actor.role,
        entityType = AuditEntityType.DECISION,
        entityId = refId,
        action = AuditAction.DEADLINE_CHANGED,
        before = json(before),
        after = json(after),
    )
}
