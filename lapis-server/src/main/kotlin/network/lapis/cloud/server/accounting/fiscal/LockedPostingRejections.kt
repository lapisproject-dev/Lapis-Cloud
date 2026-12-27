package network.lapis.cloud.server.accounting.fiscal

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.JournalPostingRejectionSnapshot
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * V1.9.399: an automatic payment posting was refused because its date lies in a closed year. The refusing transaction has rolled back
 * completely, so the trace is written in a NEW transaction: ids and dates only, never an amount or a name.
 */
internal object LockedPostingRejections {
    /** Must be called OUTSIDE any transaction. Never throws: the refusal itself already happened. */
    fun recordAfterRollback(
        origin: String,
        sourceId: Uuid,
        entryDate: LocalDate,
        lockedThrough: String,
        actorMemberId: Uuid?,
        actorRole: AccountRole?,
    ) {
        runCatching {
            transaction {
                AuditLogRecorder.record(
                    actorMemberId = actorMemberId,
                    actorRole = actorRole,
                    entityType = AuditEntityType.JOURNAL_POSTING_REJECTION,
                    entityId = sourceId,
                    action = AuditAction.CREATE,
                    before = null,
                    after =
                        Json.encodeToString(
                            JournalPostingRejectionSnapshot.serializer(),
                            JournalPostingRejectionSnapshot(
                                origin = origin,
                                sourceId = sourceId.toString(),
                                entryDate = entryDate.toString(),
                                lockedThrough = lockedThrough,
                            ),
                        ),
                )
            }
        }.onFailure {
            logger.warn { "Could not record the refused posting of $origin $sourceId: ${it::class.simpleName}" }
        }
    }
}
