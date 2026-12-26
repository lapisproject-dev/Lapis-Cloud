package network.lapis.cloud.server.audit

import network.lapis.cloud.server.db.generated.AuditLogChainStateTable
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.shared.domain.AuditChainVerificationResultDto
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.selectAll

/** V1.9.395: what `audit_log_chain_state` says the newest entry is. */
internal data class ChainStateSnapshot(
    val lastSequenceNumber: Long,
    val lastEntryHash: String?,
)

/** V1.9.395: how the chain state relates to the newest entry of the log. */
internal enum class ChainHeadStatus { MATCH, STATE_BEHIND, STATE_AHEAD, HASH_MISMATCH }

/**
 * The hash-chain walk behind `IAuditLogService.verifyChainIntegrity` (V1.9.63: moved here unchanged from `AuditLogService`, so the
 * staging seed's test verifies the chain with the production verifier and not with a test copy). Must run inside a transaction.
 */
internal object AuditChainVerifier {
    /** V1.9.395: the `audit_log_chain_state` singleton, read inside the caller's transaction (no lock). */
    fun readChainState(): ChainStateSnapshot =
        AuditLogChainStateTable
            .selectAll()
            .where { AuditLogChainStateTable.id eq AuditLogRecorder.AUDIT_LOG_CHAIN_STATE_ID }
            .singleOrNull()
            ?.let {
                ChainStateSnapshot(
                    lastSequenceNumber = it[AuditLogChainStateTable.lastSequenceNumber],
                    lastEntryHash = it[AuditLogChainStateTable.lastEntryHash],
                )
            } ?: ChainStateSnapshot(lastSequenceNumber = 0L, lastEntryHash = null)

    /** Whether a verification window `[from, to]` includes the newest entry ([newest] `null`: empty log, window from the start). */
    fun windowReachesHead(
        from: Long?,
        to: Long?,
        newest: Long?,
    ): Boolean = (to == null || to >= (newest ?: 0L)) && (from == null || from <= (newest ?: 1L))

    /** Compares the newest entry of the log ([headSequence] `null` for an empty log) with the chain state. */
    fun compareHead(
        headSequence: Long?,
        headHash: String?,
        state: ChainStateSnapshot,
    ): ChainHeadStatus {
        val sequence = headSequence ?: 0L
        return when {
            state.lastSequenceNumber > sequence -> ChainHeadStatus.STATE_AHEAD
            state.lastSequenceNumber < sequence -> ChainHeadStatus.STATE_BEHIND
            state.lastEntryHash != headHash -> ChainHeadStatus.HASH_MISMATCH
            else -> ChainHeadStatus.MATCH
        }
    }

    /**
     * [verify] plus, when [headCheck] is given (the window reaches the newest entry), the comparison with the chain state: it is what
     * detects that the newest entries were removed. Limit: removing them AND resetting the chain state together cannot be detected from
     * the database alone.
     */
    fun verify(
        rows: List<ResultRow>,
        headCheck: ChainStateSnapshot?,
    ): AuditChainVerificationResultDto {
        val result = verify(rows)
        if (!result.valid || headCheck == null) return result
        val head = rows.lastOrNull()
        val headSequence = head?.get(AuditLogEntryTable.sequenceNumber)
        val status =
            compareHead(headSequence = headSequence, headHash = head?.get(AuditLogEntryTable.entryHash), state = headCheck)
        if (status == ChainHeadStatus.MATCH) return result
        val reached = headSequence ?: 0L
        val (brokenAt, reason) =
            when (status) {
                ChainHeadStatus.STATE_AHEAD ->
                    (reached + 1) to
                        "chain state records ${headCheck.lastSequenceNumber} entries but the log ends at $reached -- " +
                        "newest entries were removed"
                ChainHeadStatus.STATE_BEHIND ->
                    (headCheck.lastSequenceNumber + 1) to
                        "chain state records only ${headCheck.lastSequenceNumber} entries but the log reaches $reached -- " +
                        "the chain state is stale or was reset"
                else -> reached to "chain state does not match the newest entry -- the entry or the chain state was changed"
            }
        return result.copy(valid = false, brokenAtSequenceNumber = brokenAt, reason = reason)
    }

    /** The result of [verifyAll]. */
    data class FullChainResult(
        val valid: Boolean,
        val headSequenceNumber: Long?,
        val headHash: String?,
        val brokenAtSequenceNumber: Long?,
        val reason: String?,
    )

    /**
     * Walks the whole log from sequence number 1 in keyset pages (O(page) memory, no row cap -- internal callers only, the RPC keeps its cap).
     * Must run inside a transaction.
     */
    fun verifyAll(pageSize: Int = 2_000): FullChainResult {
        var lastSequence = 0L
        var lastHash: String? = null
        while (true) {
            val page =
                AuditLogEntryTable
                    .selectAll()
                    .where { AuditLogEntryTable.sequenceNumber greater lastSequence }
                    .orderBy(AuditLogEntryTable.sequenceNumber to SortOrder.ASC)
                    .limit(pageSize)
                    .toList()
            if (page.isEmpty()) {
                return FullChainResult(
                    valid = true,
                    headSequenceNumber = lastSequence.takeIf { it > 0 },
                    headHash = lastHash,
                    brokenAtSequenceNumber = null,
                    reason = null,
                )
            }
            for (row in page) {
                val sequence = row[AuditLogEntryTable.sequenceNumber]
                val broken =
                    when {
                        sequence != lastSequence + 1 -> "gap in sequenceNumber"
                        row[AuditLogEntryTable.previousEntryHash] != lastHash -> "previousEntryHash does not match"
                        row.recomputedHash() != row[AuditLogEntryTable.entryHash] -> "entryHash does not match the row's own fields"
                        else -> null
                    }
                if (broken != null) {
                    return FullChainResult(
                        valid = false,
                        headSequenceNumber = lastSequence.takeIf { it > 0 },
                        headHash = lastHash,
                        brokenAtSequenceNumber = sequence,
                        reason = broken,
                    )
                }
                lastSequence = sequence
                lastHash = row[AuditLogEntryTable.entryHash]
            }
        }
    }

    private fun ResultRow.recomputedHash(): String =
        AuditHashChain.computeHash(
            AuditHashChain.ChainInput(
                sequenceNumber = this[AuditLogEntryTable.sequenceNumber],
                occurredAt = this[AuditLogEntryTable.occurredAt],
                actorMemberId = this[AuditLogEntryTable.actorMemberId],
                actorRole = this[AuditLogEntryTable.actorRole],
                entityType = this[AuditLogEntryTable.entityType],
                entityId = this[AuditLogEntryTable.entityId],
                action = this[AuditLogEntryTable.action],
                beforeSnapshot = this[AuditLogEntryTable.beforeSnapshot],
                afterSnapshot = this[AuditLogEntryTable.afterSnapshot],
                previousEntryHash = this[AuditLogEntryTable.previousEntryHash],
            ),
        )

    /**
     * Re-walks [rows] (already loaded, ordered ascending by `sequenceNumber`) and reports whether
     * every row's stored `entryHash` matches a fresh recomputation over its own fields, every
     * row's stored `previousEntryHash` matches the immediately preceding row's `entryHash`, and
     * `sequenceNumber` is gapless throughout.
     *
     * When [rows] does not start at `sequenceNumber == 1` (a windowed
     * [network.lapis.cloud.shared.rpc.IAuditLogService.verifyChainIntegrity] call), the row
     * immediately BEFORE the window is also loaded and used as the expected-previous-hash anchor
     * for the window's first row -- a windowed check still verifies the link into the rest of the
     * chain, not just internal consistency of the window in isolation. If that anchor row is
     * itself missing (predecessor was deleted), that is reported as a break at the window's own
     * first `sequenceNumber`.
     */
    fun verify(rows: List<ResultRow>): AuditChainVerificationResultDto {
        if (rows.isEmpty()) {
            return AuditChainVerificationResultDto(
                valid = true,
                checkedCount = 0,
                firstSequenceNumber = null,
                lastSequenceNumber = null,
                brokenAtSequenceNumber = null,
                reason = null,
            )
        }
        val firstSequenceNumber = rows.first()[AuditLogEntryTable.sequenceNumber]
        val lastSequenceNumber = rows.last()[AuditLogEntryTable.sequenceNumber]

        var expectedPreviousHash: String?
        if (firstSequenceNumber > 1L) {
            val anchor =
                AuditLogEntryTable
                    .selectAll()
                    .where { AuditLogEntryTable.sequenceNumber eq (firstSequenceNumber - 1) }
                    .singleOrNull()
            if (anchor == null) {
                return AuditChainVerificationResultDto(
                    valid = false,
                    checkedCount = 0,
                    firstSequenceNumber = firstSequenceNumber,
                    lastSequenceNumber = lastSequenceNumber,
                    brokenAtSequenceNumber = firstSequenceNumber,
                    reason =
                        "Predecessor row (sequenceNumber ${firstSequenceNumber - 1}) is missing -- " +
                            "cannot verify the chain link into this range",
                )
            }
            expectedPreviousHash = anchor[AuditLogEntryTable.entryHash]
        } else {
            expectedPreviousHash = null
        }

        rows.forEachIndexed { index, row ->
            val sequenceNumber = row[AuditLogEntryTable.sequenceNumber]
            if (index > 0) {
                val expectedSequenceNumber = rows[index - 1][AuditLogEntryTable.sequenceNumber] + 1
                if (sequenceNumber != expectedSequenceNumber) {
                    return AuditChainVerificationResultDto(
                        valid = false,
                        checkedCount = index,
                        firstSequenceNumber = firstSequenceNumber,
                        lastSequenceNumber = lastSequenceNumber,
                        brokenAtSequenceNumber = sequenceNumber,
                        reason = "Gap in sequenceNumber ($expectedSequenceNumber expected, got $sequenceNumber) -- a row was deleted",
                    )
                }
            }
            if (row[AuditLogEntryTable.previousEntryHash] != expectedPreviousHash) {
                return AuditChainVerificationResultDto(
                    valid = false,
                    checkedCount = index,
                    firstSequenceNumber = firstSequenceNumber,
                    lastSequenceNumber = lastSequenceNumber,
                    brokenAtSequenceNumber = sequenceNumber,
                    reason =
                        "Stored previousEntryHash does not match the preceding row's entryHash -- " +
                            "a row was tampered with, deleted, or reordered",
                )
            }
            val recomputedHash =
                AuditHashChain.computeHash(
                    AuditHashChain.ChainInput(
                        sequenceNumber = sequenceNumber,
                        occurredAt = row[AuditLogEntryTable.occurredAt],
                        actorMemberId = row[AuditLogEntryTable.actorMemberId],
                        actorRole = row[AuditLogEntryTable.actorRole],
                        entityType = row[AuditLogEntryTable.entityType],
                        entityId = row[AuditLogEntryTable.entityId],
                        action = row[AuditLogEntryTable.action],
                        beforeSnapshot = row[AuditLogEntryTable.beforeSnapshot],
                        afterSnapshot = row[AuditLogEntryTable.afterSnapshot],
                        previousEntryHash = row[AuditLogEntryTable.previousEntryHash],
                    ),
                )
            if (recomputedHash != row[AuditLogEntryTable.entryHash]) {
                return AuditChainVerificationResultDto(
                    valid = false,
                    checkedCount = index + 1,
                    firstSequenceNumber = firstSequenceNumber,
                    lastSequenceNumber = lastSequenceNumber,
                    brokenAtSequenceNumber = sequenceNumber,
                    reason =
                        "Stored entryHash does not match a fresh recomputation of this row's own fields -- " +
                            "row content was tampered with",
                )
            }
            expectedPreviousHash = recomputedHash
        }

        return AuditChainVerificationResultDto(
            valid = true,
            checkedCount = rows.size,
            firstSequenceNumber = firstSequenceNumber,
            lastSequenceNumber = lastSequenceNumber,
            brokenAtSequenceNumber = null,
            reason = null,
        )
    }
}
