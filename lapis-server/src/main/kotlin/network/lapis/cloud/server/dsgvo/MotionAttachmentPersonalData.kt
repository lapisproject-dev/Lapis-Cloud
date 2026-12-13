package network.lapis.cloud.server.dsgvo

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import network.lapis.cloud.server.config.SecretEnv
import network.lapis.cloud.server.db.generated.MotionAttachmentTable
import network.lapis.cloud.server.governance.attachments.MotionAttachmentStore
import network.lapis.cloud.shared.domain.ErasureMode
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.io.File
import kotlin.uuid.Uuid

/** Same root `Application.module` computes for `documentStorageRoot`; re-derived like in [CommunicationPersonalData] (no storage root reaches a contributor). */
private val motionAttachmentStorageRoot: File
    get() = File(SecretEnv.get("LAPIS_DOCUMENT_STORAGE_ROOT") ?: "build/document-storage")

/**
 * V1.9.369 -- files attached to motions ([MotionAttachmentTable]).
 *
 * **Export (Art. 15)**: per attachment the member uploaded: motion id (`null` while pending), name, type, size, instant and the state
 * (`PENDING` / `SUBMITTED`). Never the file, never its storage key.
 *
 * **Erasure**: PENDING uploads are deleted in every mode (nobody else has an interest in them). A SUBMITTED attachment is part of a
 * motion that is visible to all members -- exactly like `motion.text` -- so it is retained in the normal mode and deleted (row and file)
 * only under [ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED]. Rows first (FK), then the files; the files are removed inside the
 * transaction (a contributor has no after-commit hook; a rollback leaves a row without a file, which downloads as 404 and is cleaned up
 * by a repeated erasure). All writes go through [MotionAttachmentStore] (a tripwire pins that).
 */
object MotionAttachmentPersonalData : MemberPersonalDataContributor {
    override val sectionKey = "motionAttachments"
    override val displayName = "Antragsanhänge"
    override val coveredTables = setOf(MotionAttachmentTable)

    override fun exportMember(memberId: Uuid) =
        buildJsonObject {
            putJsonArray("motionAttachments") {
                MotionAttachmentTable
                    .selectAll()
                    .where { MotionAttachmentTable.uploaderId eq memberId }
                    .orderBy(MotionAttachmentTable.createdAt to SortOrder.ASC, MotionAttachmentTable.id to SortOrder.ASC)
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("motionId", row[MotionAttachmentTable.motionId]?.toString())
                                put("fileName", row[MotionAttachmentTable.originalFilename])
                                put("mimeType", row[MotionAttachmentTable.mimeType])
                                put("sizeBytes", row[MotionAttachmentTable.sizeBytes])
                                put("createdAt", row[MotionAttachmentTable.createdAt].toString())
                                put("state", if (row[MotionAttachmentTable.motionId] == null) "PENDING" else "SUBMITTED")
                            },
                        )
                    }
            }
        }

    override fun eraseMember(
        memberId: Uuid,
        mode: ErasureMode,
    ): List<TableErasureOutcome> {
        val uploadedBefore = MotionAttachmentTable.selectAll().where { MotionAttachmentTable.uploaderId eq memberId }.count()
        val pendingKeys = MotionAttachmentStore.deletePendingForUploaderInTx(memberId)
        val submittedKeys =
            if (mode == ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED) {
                MotionAttachmentStore.deleteAllUploadedByInTx(memberId)
            } else {
                emptyList()
            }
        val keys = pendingKeys + submittedKeys
        if (keys.isNotEmpty()) MotionAttachmentStore.deleteFiles(root = motionAttachmentStorageRoot, keys = keys)
        return listOf(
            TableErasureOutcome(
                table = "motion_attachment",
                rowsDeleted = keys.size,
                rowsRetained = (uploadedBefore - keys.size).toInt(),
                retentionReason =
                    "Teil eines fuer alle Mitglieder sichtbaren Antrags, wie motion.text; nur unter " +
                        "HARD_DELETE_WHERE_UNCONSTRAINED werden die selbst hochgeladenen Dateien samt Zeilen geloescht",
            ),
        )
    }
}
