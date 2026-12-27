package network.lapis.cloud.server.accounting.receipts

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CertifiedReversalRejectionSnapshot
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/** V1.9.400 -- the trace of a refused reversal of a certified donation. The refusing transaction rolled back, so this writes a new one. */
internal object CertifiedReversalRejections {
    /** Must be called OUTSIDE any transaction. Never throws: the refusal itself already happened. */
    fun recordAfterRollback(
        entryId: Uuid,
        actor: CurrentMember,
    ) {
        runCatching {
            transaction {
                AuditLogRecorder.record(
                    actorMemberId = actor.memberId,
                    actorRole = actor.role,
                    entityType = AuditEntityType.CERTIFIED_REVERSAL_REJECTION,
                    entityId = entryId,
                    action = AuditAction.CREATE,
                    before = null,
                    after =
                        Json.encodeToString(
                            CertifiedReversalRejectionSnapshot.serializer(),
                            CertifiedReversalRejectionSnapshot(journalEntryId = entryId.toString()),
                        ),
                )
            }
        }.onFailure { logger.warn { "Could not record the refused reversal of $entryId: ${it::class.simpleName}" } }
    }
}
