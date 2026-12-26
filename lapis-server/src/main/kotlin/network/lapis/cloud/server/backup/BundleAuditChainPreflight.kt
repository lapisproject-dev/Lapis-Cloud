package network.lapis.cloud.server.backup

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import network.lapis.cloud.server.audit.AuditHashChain
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import java.util.zip.ZipFile
import kotlin.uuid.Uuid

/** Upper bound of audit entries a bundle may carry: the check keeps two hashes per entry in memory. */
private const val MAX_AUDIT_ENTRIES = 2_000_000

private const val AUDIT_ENTRY_TABLE = "audit_log_entry"
private const val CHAIN_STATE_TABLE = "audit_log_chain_state"

/** V1.9.396 -- a stored hash is exactly 64 lower-case hex digits; anything else is refused BEFORE it is compared or recomputed. */
private val HASH_PATTERN = Regex("^[0-9a-f]{64}$")

/** How the bundle's chain state relates to its own audit log. */
internal enum class BundleChainVerdict { CONSISTENT, LEGACY_STATE_BEHIND, NOTHING_TO_CHECK }

/**
 * V1.9.395 -- verifies the audit hash chain of a bundle BEFORE the first row is written, so a broken chain is refused with the target
 * untouched. The entry file is ordered by primary key, not by sequence number: each row's own hash is recomputed while streaming, only the
 * two hashes per sequence number are kept. Messages name sequence numbers only, never a hash or a snapshot.
 */
internal object BundleAuditChainPreflight {
    private class Link(
        val previous: String?,
        val hash: String,
    )

    fun check(
        zip: ZipFile,
        manifest: BackupManifest,
    ): BundleChainVerdict {
        val names = manifest.tables.map { it.tableName }.toSet()
        val hasEntries = AUDIT_ENTRY_TABLE in names
        val hasState = CHAIN_STATE_TABLE in names
        if (!hasEntries && !hasState) return BundleChainVerdict.NOTHING_TO_CHECK

        val links = HashMap<Long, Link>()
        if (hasEntries) {
            forEachRow(zip = zip, table = AUDIT_ENTRY_TABLE) { row ->
                if (links.size >= MAX_AUDIT_ENTRIES) broken("more than $MAX_AUDIT_ENTRIES entries")
                val (sequence, link) = readEntry(row)
                if (links.put(sequence, link) != null) broken("sequence number $sequence occurs twice")
            }
        }
        var previous: String? = null
        for (sequence in 1L..links.size.toLong()) {
            val link = links[sequence] ?: broken("sequence number $sequence is missing")
            if (link.previous != previous) broken("entry $sequence does not link to its predecessor")
            previous = link.hash
        }
        if (!hasState) broken("the chain state is missing")

        var state: Pair<Long, String?>? = null
        forEachRow(zip = zip, table = CHAIN_STATE_TABLE) { row ->
            val sequence = row.text("last_sequence_number")?.toLongOrNull() ?: broken("the chain state is unreadable")
            if (state != null) broken("more than one chain state row")
            val hash = row.text("last_entry_hash")
            if (hash != null && !HASH_PATTERN.matches(hash)) broken("the chain state hash is malformed")
            state = sequence to hash
        }
        val (stateSequence, stateHash) = state ?: broken("the chain state is missing")
        val head = links.size.toLong()
        if (stateSequence < 0 || stateSequence > head) {
            broken("the chain state records $stateSequence entries but the log ends at $head")
        }
        val expected = if (stateSequence == 0L) null else links.getValue(stateSequence).hash
        if (stateHash != expected) broken("the chain state does not match entry $stateSequence")
        return if (stateSequence == head) BundleChainVerdict.CONSISTENT else BundleChainVerdict.LEGACY_STATE_BEHIND
    }

    private fun broken(reason: String): Nothing = throw IncompatibleBundleException("Bundle's audit chain is broken: $reason")

    private fun forEachRow(
        zip: ZipFile,
        table: String,
        block: (JsonObject) -> Unit,
    ) {
        val entry =
            zip.getEntry(DATA_ENTRY_PREFIX + table + ".jsonl")
                ?: throw IncompatibleBundleException("Bundle is missing data file for table '$table'")
        zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val row =
                    try {
                        Json.parseToJsonElement(line).jsonObject
                    } catch (e: IllegalArgumentException) {
                        broken("a row of '$table' is not readable")
                    }
                block(row)
            }
        }
    }

    private fun JsonObject.text(column: String): String? {
        val value = this[column]
        return if (value == null || value == JsonNull) null else (value as? JsonPrimitive)?.content
    }

    /** Recomputes one row's hash from the JSON values, decoded the way [JdbcRowCodec] writes them. */
    private fun readEntry(row: JsonObject): Pair<Long, Link> {
        val sequence = row.text("sequence_number")?.toLongOrNull() ?: broken("a row has no sequence number")
        val entryHash = row.text("entry_hash") ?: broken("entry $sequence has no hash")
        if (!HASH_PATTERN.matches(entryHash)) broken("entry $sequence has a malformed hash")
        val previous = row.text("previous_entry_hash")
        if (previous != null && !HASH_PATTERN.matches(previous)) broken("entry $sequence has a malformed predecessor hash")
        val computed =
            try {
                AuditHashChain.computeHash(
                    AuditHashChain.ChainInput(
                        sequenceNumber = sequence,
                        occurredAt = LocalDateTime.parse(row.text("occurred_at")!!),
                        actorMemberId = row.text("actor_member_id")?.let { Uuid.parse(it) },
                        actorRole = row.text("actor_role")?.let { AccountRole.valueOf(it) },
                        entityType = AuditEntityType.valueOf(row.text("entity_type")!!),
                        entityId = Uuid.parse(row.text("entity_id")!!),
                        action = AuditAction.valueOf(row.text("action")!!),
                        beforeSnapshot = row.text("before_snapshot"),
                        afterSnapshot = row.text("after_snapshot"),
                        previousEntryHash = previous,
                    ),
                )
            } catch (e: IllegalArgumentException) {
                broken("entry $sequence has an unreadable value")
            } catch (e: NullPointerException) {
                broken("entry $sequence has a missing value")
            }
        if (computed != entryHash) broken("entry $sequence does not match its hash")
        return sequence to Link(previous = previous, hash = entryHash)
    }
}
