package network.lapis.cloud.server.governance.attachments

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.attachments.resolveContainedAttachmentFile
import network.lapis.cloud.server.db.generated.MotionAttachmentTable
import network.lapis.cloud.shared.domain.AttachmentRules
import network.lapis.cloud.shared.domain.MotionAttachmentDto
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.io.File
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * V1.9.369 -- limits of PENDING (not yet submitted) motion uploads, per uploader. The rolling window counts pending AND submitted
 * uploads (submitted files are permanent), so nobody can fill the storage by looping upload -> submit -> withdraw.
 */
internal object MotionPendingLimits {
    const val MAX_FILES_PENDING = AttachmentRules.MAX_FILES
    const val MAX_BYTES_PENDING: Long = AttachmentRules.MAX_TOTAL_BYTES
    const val PENDING_TTL_HOURS = 24L
    const val ROLLING_WINDOW_HOURS = 24L
    const val MAX_FILES_PER_WINDOW = 50
    const val MAX_BYTES_PER_WINDOW: Long = 100L * 1024 * 1024
}

/** One stored motion attachment. [motionId] is `null` while the upload is pending. */
internal data class StoredMotionAttachment(
    val id: Uuid,
    val motionId: Uuid?,
    val uploaderId: Uuid,
    val storageKey: String,
    val fileName: String,
    val nameKey: String,
    val mimeType: String,
    val textCharset: String?,
    val sizeBytes: Long,
    val createdAt: LocalDateTime,
) {
    fun toDto() = MotionAttachmentDto(id = id.toString(), fileName = fileName, mimeType = mimeType, sizeBytes = sizeBytes)
}

/**
 * V1.9.369 -- the ONLY reader and writer of `motion_attachment` (exceptions: the DSGVO contributor and the backup catalog; a tripwire
 * enforces it). Every function except [deleteFiles] runs inside the caller's transaction. Rows are always ordered `created_at, id`.
 * There is deliberately NO role in any predicate: a submitted attachment is visible to every active member (like the motion text), a
 * pending one only to its uploader.
 */
internal object MotionAttachmentStore {
    private const val LIST_CHUNK_SIZE = 1_000

    /** The attachment [id] if [viewer] may download it (submitted: any; pending: only the uploader), in ONE query; else `null`. */
    fun findDownloadableFor(
        id: Uuid,
        viewer: Uuid,
    ): StoredMotionAttachment? =
        MotionAttachmentTable
            .selectAll()
            .where {
                (MotionAttachmentTable.id eq id) and
                    (
                        MotionAttachmentTable.motionId.isNotNull() or
                            (MotionAttachmentTable.motionId.isNull() and (MotionAttachmentTable.uploaderId eq viewer))
                    )
            }.singleOrNull()
            ?.toStored()

    /** Number and total size of all pending uploads of [uploader]. */
    fun pendingForUploader(uploader: Uuid): Pair<Long, Long> {
        val sizes =
            MotionAttachmentTable
                .select(MotionAttachmentTable.sizeBytes)
                .where { MotionAttachmentTable.motionId.isNull() and (MotionAttachmentTable.uploaderId eq uploader) }
                .map { it[MotionAttachmentTable.sizeBytes] }
        return sizes.size.toLong() to sizes.sum()
    }

    /** Number and total size of ALL uploads (pending and submitted) of [uploader] created at or after [since]. */
    fun uploadedSince(
        uploader: Uuid,
        since: LocalDateTime,
    ): Pair<Long, Long> {
        val sizes =
            MotionAttachmentTable
                .select(MotionAttachmentTable.sizeBytes)
                .where { (MotionAttachmentTable.uploaderId eq uploader) and (MotionAttachmentTable.createdAt greaterEq since) }
                .map { it[MotionAttachmentTable.sizeBytes] }
        return sizes.size.toLong() to sizes.sum()
    }

    fun pendingNameKeyExists(
        uploader: Uuid,
        nameKey: String,
    ): Boolean =
        MotionAttachmentTable
            .select(MotionAttachmentTable.id)
            .where {
                MotionAttachmentTable.motionId.isNull() and
                    (MotionAttachmentTable.uploaderId eq uploader) and
                    (MotionAttachmentTable.nameKey eq nameKey)
            }.limit(1)
            .any()

    /** The pending uploads of [uploader], upload order (so a rebuilt form can show them again). */
    fun listPendingFor(uploader: Uuid): List<StoredMotionAttachment> =
        MotionAttachmentTable
            .selectAll()
            .where { MotionAttachmentTable.motionId.isNull() and (MotionAttachmentTable.uploaderId eq uploader) }
            .orderBy(MotionAttachmentTable.createdAt to SortOrder.ASC, MotionAttachmentTable.id to SortOrder.ASC)
            .map { it.toStored() }

    @Suppress("LongParameterList")
    fun insertPendingInTx(
        attachmentId: Uuid,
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
        MotionAttachmentTable.insert {
            it[id] = attachmentId
            it[motionId] = null
            it[uploaderId] = uploader
            it[MotionAttachmentTable.storageKey] = storageKey
            it[originalFilename] = fileName
            it[MotionAttachmentTable.nameKey] = nameKey
            it[MotionAttachmentTable.mimeType] = mimeType
            it[MotionAttachmentTable.textCharset] = textCharset
            it[MotionAttachmentTable.sizeBytes] = sizeBytes
            it[MotionAttachmentTable.sha256] = sha256
            it[MotionAttachmentTable.createdAt] = createdAt
        }
    }

    /**
     * Deletes the PENDING upload [id] of [uploader] and returns its storage key (the file is removed AFTER the commit). `null` for an
     * unknown, foreign or already submitted id -- the caller answers all of them identically.
     */
    fun deletePendingInTx(
        id: Uuid,
        uploader: Uuid,
    ): String? {
        val row =
            MotionAttachmentTable
                .select(MotionAttachmentTable.storageKey)
                .where {
                    (MotionAttachmentTable.id eq id) and
                        MotionAttachmentTable.motionId.isNull() and
                        (MotionAttachmentTable.uploaderId eq uploader)
                }.forUpdate()
                .singleOrNull() ?: return null
        MotionAttachmentTable.deleteWhere { (MotionAttachmentTable.id eq id) and MotionAttachmentTable.motionId.isNull() }
        return row[MotionAttachmentTable.storageKey]
    }

    /**
     * Assigns the pending uploads [ids] of [uploader] to [motionId], atomically with the motion insert (the caller's transaction).
     * Returns the attached rows in upload order, or `null` if ANYTHING is off: empty list, duplicate id, more than
     * [AttachmentRules.MAX_FILES], an id that is unknown, foreign or already assigned, more than [AttachmentRules.MAX_TOTAL_BYTES], or a
     * duplicate file name. The caller turns `null` into ONE uniform error (no oracle).
     */
    fun attachPendingInTx(
        ids: List<Uuid>,
        uploader: Uuid,
        motionId: Uuid,
    ): List<StoredMotionAttachment>? {
        if (ids.isEmpty() || ids.size != ids.toSet().size || ids.size > AttachmentRules.MAX_FILES) return null
        val rows =
            MotionAttachmentTable
                .selectAll()
                .where {
                    (MotionAttachmentTable.id inList ids) and
                        MotionAttachmentTable.motionId.isNull() and
                        (MotionAttachmentTable.uploaderId eq uploader)
                }.orderBy(MotionAttachmentTable.createdAt to SortOrder.ASC, MotionAttachmentTable.id to SortOrder.ASC)
                .forUpdate()
                .map { it.toStored() }
        if (rows.size != ids.size) return null
        if (rows.sumOf { it.sizeBytes } > AttachmentRules.MAX_TOTAL_BYTES) return null
        if (rows.map { it.nameKey }.toSet().size != rows.size) return null
        MotionAttachmentTable.update({ (MotionAttachmentTable.id inList ids) and MotionAttachmentTable.motionId.isNull() }) {
            it[MotionAttachmentTable.motionId] = motionId
        }
        return rows.map { it.copy(motionId = motionId) }
    }

    /** The attachments of [motionIds] in ONE query per chunk (no N+1), upload order per motion. */
    fun listForMotions(motionIds: Collection<Uuid>): Map<Uuid, List<MotionAttachmentDto>> {
        if (motionIds.isEmpty()) return emptyMap()
        val result = LinkedHashMap<Uuid, MutableList<MotionAttachmentDto>>()
        motionIds.distinct().chunked(LIST_CHUNK_SIZE).forEach { chunk ->
            MotionAttachmentTable
                .selectAll()
                .where { MotionAttachmentTable.motionId inList chunk }
                .orderBy(MotionAttachmentTable.createdAt to SortOrder.ASC, MotionAttachmentTable.id to SortOrder.ASC)
                .forEach { row ->
                    val owner = row[MotionAttachmentTable.motionId] ?: return@forEach
                    result.getOrPut(owner) { mutableListOf() } += row.toStored().toDto()
                }
        }
        return result
    }

    /** DSGVO hard delete: every attachment [memberId] uploaded (submitted AND pending). Returns the storage keys. */
    fun deleteAllUploadedByInTx(memberId: Uuid): List<String> {
        val keys =
            MotionAttachmentTable
                .select(MotionAttachmentTable.storageKey)
                .where { MotionAttachmentTable.uploaderId eq memberId }
                .map { it[MotionAttachmentTable.storageKey] }
        MotionAttachmentTable.deleteWhere { uploaderId eq memberId }
        return keys
    }

    /** DSGVO (every mode): the pending uploads of [memberId] have no value for anybody else. */
    fun deletePendingForUploaderInTx(memberId: Uuid): List<String> {
        val keys =
            MotionAttachmentTable
                .select(MotionAttachmentTable.storageKey)
                .where { MotionAttachmentTable.uploaderId eq memberId and MotionAttachmentTable.motionId.isNull() }
                .map { it[MotionAttachmentTable.storageKey] }
        MotionAttachmentTable.deleteWhere { (uploaderId eq memberId) and motionId.isNull() }
        return keys
    }

    /**
     * Retention: deletes up to [batchSize] PENDING rows created before [cutoff] and returns their storage keys. The rows are locked
     * (`FOR UPDATE`) first, so a submit that assigns one of them at the same moment either wins (the row no longer matches) or loses
     * (the row is gone and the submit fails uniformly) -- a file is never deleted behind a surviving row.
     */
    fun purgePendingDueInTx(
        cutoff: LocalDateTime,
        batchSize: Int,
    ): List<String> {
        val due =
            MotionAttachmentTable
                .select(MotionAttachmentTable.id, MotionAttachmentTable.storageKey)
                .where { MotionAttachmentTable.motionId.isNull() and (MotionAttachmentTable.createdAt less cutoff) }
                .orderBy(MotionAttachmentTable.id to SortOrder.ASC)
                .limit(batchSize)
                .forUpdate()
                .map { it[MotionAttachmentTable.id] to it[MotionAttachmentTable.storageKey] }
        if (due.isEmpty()) return emptyList()
        val ids = due.map { it.first }
        MotionAttachmentTable.deleteWhere { (id inList ids) and motionId.isNull() }
        return due.map { it.second }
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
        if (failed > 0) logger.warn { "motion attachment cleanup: $failed file(s) could not be deleted" }
    }

    private fun ResultRow.toStored() =
        StoredMotionAttachment(
            id = this[MotionAttachmentTable.id],
            motionId = this[MotionAttachmentTable.motionId],
            uploaderId = this[MotionAttachmentTable.uploaderId],
            storageKey = this[MotionAttachmentTable.storageKey],
            fileName = this[MotionAttachmentTable.originalFilename],
            nameKey = this[MotionAttachmentTable.nameKey],
            mimeType = this[MotionAttachmentTable.mimeType],
            textCharset = this[MotionAttachmentTable.textCharset],
            sizeBytes = this[MotionAttachmentTable.sizeBytes],
            createdAt = this[MotionAttachmentTable.createdAt],
        )
}
