package network.lapis.cloud.server.backup

import network.lapis.cloud.server.audit.AuditChainVerifier
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.audit.ChainHeadStatus
import network.lapis.cloud.server.db.generated.AuditLogChainStateTable
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/** What [AuditChainReconciler.afterRestore] found. */
internal sealed interface ReconcileOutcome {
    data object Consistent : ReconcileOutcome

    data class Advanced(
        val from: Long,
        val to: Long,
    ) : ReconcileOutcome

    data class Broken(
        val reason: String,
    ) : ReconcileOutcome
}

/**
 * V1.9.395 -- brings `audit_log_chain_state` in line with the restored log BEFORE anything is appended to it. Only the provable case is
 * repaired: the whole chain verifies and the state is BEHIND the head while pointing at an entry of that chain (a bundle exported under
 * write load before V1.9.395 read the state table before the entry table). Everything else is left exactly as it is.
 */
internal object AuditChainReconciler {
    fun afterRestore(database: Database): ReconcileOutcome =
        transaction(database) {
            val chain = AuditChainVerifier.verifyAll()
            if (!chain.valid) {
                return@transaction ReconcileOutcome.Broken(
                    "${chain.reason} at sequence number ${chain.brokenAtSequenceNumber}",
                )
            }
            val state = AuditChainVerifier.readChainState()
            val head = chain.headSequenceNumber ?: 0L
            when (AuditChainVerifier.compareHead(headSequence = chain.headSequenceNumber, headHash = chain.headHash, state = state)) {
                ChainHeadStatus.MATCH -> ReconcileOutcome.Consistent
                ChainHeadStatus.STATE_AHEAD ->
                    ReconcileOutcome.Broken(
                        "chain state records ${state.lastSequenceNumber} entries but the log ends at $head",
                    )
                ChainHeadStatus.HASH_MISMATCH -> ReconcileOutcome.Broken("chain state does not match the newest entry")
                ChainHeadStatus.STATE_BEHIND -> {
                    val anchored =
                        if (state.lastSequenceNumber == 0L) {
                            state.lastEntryHash == null
                        } else {
                            AuditLogEntryTable
                                .selectAll()
                                .where { AuditLogEntryTable.sequenceNumber eq state.lastSequenceNumber }
                                .singleOrNull()
                                ?.get(AuditLogEntryTable.entryHash) == state.lastEntryHash
                        }
                    if (!anchored) {
                        ReconcileOutcome.Broken("chain state points at no entry of the log")
                    } else {
                        AuditLogChainStateTable.update({ AuditLogChainStateTable.id eq AuditLogRecorder.AUDIT_LOG_CHAIN_STATE_ID }) {
                            it[lastSequenceNumber] = head
                            it[lastEntryHash] = chain.headHash
                        }
                        ReconcileOutcome.Advanced(from = state.lastSequenceNumber, to = head)
                    }
                }
            }
        }
}
