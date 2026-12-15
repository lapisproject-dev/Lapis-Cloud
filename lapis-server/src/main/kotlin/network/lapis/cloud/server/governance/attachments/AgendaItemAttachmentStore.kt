package network.lapis.cloud.server.governance.attachments

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.attachments.resolveContainedAttachmentFile
import network.lapis.cloud.server.db.generated.AgendaItemAttachmentTable
import network.lapis.cloud.shared.domain.AgendaItemAttachmentDto
import network.lapis.cloud.shared.domain.AttachmentRules
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.io.File
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * V1.9.377 -- limits of the files attached to ONE agenda item and the rolling-window budget per uploader. The per-item limits are the
 * shared [AttachmentRules] (5 files, 20 MiB together, 10 MiB each); the window budget keeps one account from filling the storage.
 */
internal object AgendaAttachmentLimits {
    const val MAX_FILES_PER_ITEM = AttachmentRules.MAX_FILES
    const val MAX_BYTES_PER_ITEM: Long = AttachmentRules.MAX_TOTAL_BYTES
    const val ROLLING_WINDOW_HOURS = 24L
    const val MAX_FILES_PER_WINDOW = 100
    const val MAX_BYTES_PER_WINDOW: Long = 500L * 1024 * 1024
}

/** One stored agenda attachment. */
internal data class StoredAgendaItemAttachment(
    val id: Uuid,
    val agendaItemId: Uuid,
    val uploaderId: Uuid,
    val storageKey: String,
    val fileName: String,
    val nameKey: String,
    val mimeType: String,
    val textCharset: String?,
    val sizeBytes: Long,
    val sha256: String,
    val createdAt: LocalDateTime,
) {
    fun toDto() = AgendaItemAttachmentDto(id = id.toString(), fileName = fileName, mimeType = mimeType, sizeBytes = sizeBytes)
}

/**
 * V1.9.377 -- the ONLY reader and writer of `agenda_item_attachment` (exceptions: the DSGVO contributor and the backup catalog; a
 * tripwire enforces it). Every function except [deleteFiles] runs inside the caller's transaction, which MUST hold the Sitzung row lock
 * (`AgendaAttachmentLock.lockForItemInTx`) for every write. Rows are always ordered `created_at, id`. There is deliberately NO role in
 * any predicate here: who may write is decided by the routes/service, who may read is every active organization member.
 */
internal object AgendaItemAttachmentStore {
    private const val LIST_CHUNK_SIZE = 1_000

    fun find(id: Uuid): StoredAgendaItemAttachment? =
        AgendaItemAttachmentTable
            .selectAll()
            .where { AgendaItemAttachmentTable.id eq id }
            .singleOrNull()
            ?.toStored()

    /** Number and total size of the files of [itemId]. */
    fun statsForItem(itemId: Uuid): Pair<Long, Long> {
        val sizes =
            AgendaItemAttachmentTable
                .select(AgendaItemAttachmentTable.sizeBytes)
                .where { AgendaItemAttachmentTable.agendaItemId eq itemId }
                .map { it[AgendaItemAttachmentTable.sizeBytes] }
        return sizes.size.toLong() to sizes.sum()
    }

    fun nameKeyExistsForItem(
        itemId: Uuid,
        nameKey: String,
    ): Boolean =
        AgendaItemAttachmentTable
            .select(AgendaItemAttachmentTable.id)
            .where { (AgendaItemAttachmentTable.agendaItemId eq itemId) and (AgendaItemAttachmentTable.nameKey eq nameKey) }
            .limit(1)
            .any()

    /** Number and total size of ALL uploads of [uploader] created at or after [since]. */
    fun uploadedSince(
        uploader: Uuid,
        since: LocalDateTime,
    ): Pair<Long, Long> {
        val sizes =
            AgendaItemAttachmentTable
                .select(AgendaItemAttachmentTable.sizeBytes)
                .where { (AgendaItemAttachmentTable.uploaderId eq uploader) and (AgendaItemAttachmentTable.createdAt greaterEq since) }
                .map { it[AgendaItemAttachmentTable.sizeBytes] }
        return sizes.size.toLong() to sizes.sum()
    }

    @Suppress("LongParameterList")
    fun insertInTx(
        attachmentId: Uuid,
        itemId: Uuid,
        uploader: Uuid,
        storageKey: String,
        fileName: String,
        nameKey: String,
        mimeType: String,
        textCharset: String?,
        sizeBytes: Long,
        sha256: String,
        createdAt: LocalDateTime,
    ) {
        AgendaItemAttachmentTable.insert {
            it[id] = attachmentId
            it[agendaItemId] = itemId
            it[uploaderId] = uploader
            it[AgendaItemAttachmentTable.storageKey] = storageKey
            it[originalFilename] = fileName
            it[AgendaItemAttachmentTable.nameKey] = nameKey
            it[AgendaItemAttachmentTable.mimeType] = mimeType
            it[AgendaItemAttachmentTable.textCharset] = textCharset
            it[AgendaItemAttachmentTable.sizeBytes] = sizeBytes
            it[AgendaItemAttachmentTable.sha256] = sha256
            it[AgendaItemAttachmentTable.createdAt] = createdAt
        }
    }

    /** Deletes the file row [id] if it still belongs to [itemId] and returns it (the file itself is removed AFTER the commit); else `null`. */
    fun deleteInTx(
        id: Uuid,
        itemId: Uuid,
    ): StoredAgendaItemAttachment? {
        val row =
            AgendaItemAttachmentTable
                .selectAll()
                .where { (AgendaItemAttachmentTable.id eq id) and (AgendaItemAttachmentTable.agendaItemId eq itemId) }
                .singleOrNull()
                ?.toStored() ?: return null
        AgendaItemAttachmentTable.deleteWhere { AgendaItemAttachmentTable.id eq id }
        return row
    }

    /** Cascade of `removeAgendaItem`: every file row of [itemId], upload order. The files are removed AFTER the commit. */
    fun deleteAllForItemInTx(itemId: Uuid): List<StoredAgendaItemAttachment> {
        val rows =
            AgendaItemAttachmentTable
                .selectAll()
                .where { AgendaItemAttachmentTable.agendaItemId eq itemId }
                .orderBy(AgendaItemAttachmentTable.createdAt to SortOrder.ASC, AgendaItemAttachmentTable.id to SortOrder.ASC)
                .map { it.toStored() }
        if (rows.isNotEmpty()) AgendaItemAttachmentTable.deleteWhere { agendaItemId eq itemId }
        return rows
    }

    /** The attachments of [itemIds] in ONE query per chunk (no N+1), upload order per item. */
    fun listForItems(itemIds: Collection<Uuid>): Map<Uuid, List<AgendaItemAttachmentDto>> {
        if (itemIds.isEmpty()) return emptyMap()
        val result = LinkedHashMap<Uuid, MutableList<AgendaItemAttachmentDto>>()
        itemIds.distinct().chunked(LIST_CHUNK_SIZE).forEach { chunk ->
            AgendaItemAttachmentTable
                .selectAll()
                .where { AgendaItemAttachmentTable.agendaItemId inList chunk }
                .orderBy(AgendaItemAttachmentTable.createdAt to SortOrder.ASC, AgendaItemAttachmentTable.id to SortOrder.ASC)
                .forEach { row ->
                    result.getOrPut(row[AgendaItemAttachmentTable.agendaItemId]) { mutableListOf() } += row.toStored().toDto()
                }
        }
        return result
    }

    /** DSGVO hard delete: every attachment [memberId] uploaded. Returns the storage keys. */
    fun deleteAllUploadedByInTx(memberId: Uuid): List<String> {
        val keys =
            AgendaItemAttachmentTable
                .select(AgendaItemAttachmentTable.storageKey)
                .where { AgendaItemAttachmentTable.uploaderId eq memberId }
                .map { it[AgendaItemAttachmentTable.storageKey] }
        AgendaItemAttachmentTable.deleteWhere { uploaderId eq memberId }
        return keys
    }

    /** Removes the files of [keys] under [root] (each contained in the root); a failure is only counted, never names a file. */
    fun deleteFiles(
        root: File,
        keys: Collection<String>,
    ) {
        var failed = 0
        for (key in keys) {
            val file = resolveContainedAttachmentFile(root = root, storageKey = key) ?: continue
            if (file.exists() && !runCatching { file.delete() }.getOrDefault(false)) failed++
        }
        if (failed > 0) logger.warn { "agenda attachment cleanup: $failed file(s) could not be deleted" }
    }

    private fun ResultRow.toStored() =
        StoredAgendaItemAttachment(
            id = this[AgendaItemAttachmentTable.id],
            agendaItemId = this[AgendaItemAttachmentTable.agendaItemId],
            uploaderId = this[AgendaItemAttachmentTable.uploaderId],
            storageKey = this[AgendaItemAttachmentTable.storageKey],
            fileName = this[AgendaItemAttachmentTable.originalFilename],
            nameKey = this[AgendaItemAttachmentTable.nameKey],
            mimeType = this[AgendaItemAttachmentTable.mimeType],
            textCharset = this[AgendaItemAttachmentTable.textCharset],
            sizeBytes = this[AgendaItemAttachmentTable.sizeBytes],
            sha256 = this[AgendaItemAttachmentTable.sha256],
            createdAt = this[AgendaItemAttachmentTable.createdAt],
        )
}
