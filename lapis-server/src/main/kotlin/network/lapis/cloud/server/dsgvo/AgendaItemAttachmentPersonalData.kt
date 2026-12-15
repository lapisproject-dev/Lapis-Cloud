package network.lapis.cloud.server.dsgvo

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import network.lapis.cloud.server.config.SecretEnv
import network.lapis.cloud.server.db.generated.AgendaItemAttachmentTable
import network.lapis.cloud.server.governance.attachments.AgendaItemAttachmentStore
import network.lapis.cloud.shared.domain.ErasureMode
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.io.File
import kotlin.uuid.Uuid

/** Same root `Application.module` computes for `documentStorageRoot`; re-derived like in [MotionAttachmentPersonalData] (no storage root reaches a contributor). */
private val agendaAttachmentStorageRoot: File
    get() = File(SecretEnv.get("LAPIS_DOCUMENT_STORAGE_ROOT") ?: "build/document-storage")

/**
 * V1.9.377 -- files attached to agenda items ([AgendaItemAttachmentTable]).
 *
 * **Export (Art. 15)**: per attachment the member uploaded: agenda item id, name, type, size and instant. Never the file, never its
 * storage key.
 *
 * **Erasure**: an agenda attachment is a Sitzung document that every active member can read -- an organisational record like the agenda
 * item itself -- so it is retained in the normal mode. Only under [ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED] the files the member
 * uploaded are deleted (row and file), like the motion attachments. Rows first (FK), then the files; the files are removed inside the
 * transaction (a contributor has no after-commit hook; a rollback leaves a row without a file, which downloads as 404 and is cleaned up
 * by a repeated erasure). All writes go through [AgendaItemAttachmentStore] (a tripwire pins that).
 */
object AgendaItemAttachmentPersonalData : MemberPersonalDataContributor {
    override val sectionKey = "agendaItemAttachments"
    override val displayName = "Anhänge an Tagesordnungspunkten"
    override val coveredTables = setOf(AgendaItemAttachmentTable)

    override fun exportMember(memberId: Uuid) =
        buildJsonObject {
            putJsonArray("agendaItemAttachments") {
                AgendaItemAttachmentTable
                    .selectAll()
                    .where { AgendaItemAttachmentTable.uploaderId eq memberId }
                    .orderBy(AgendaItemAttachmentTable.createdAt to SortOrder.ASC, AgendaItemAttachmentTable.id to SortOrder.ASC)
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("agendaItemId", row[AgendaItemAttachmentTable.agendaItemId].toString())
                                put("fileName", row[AgendaItemAttachmentTable.originalFilename])
                                put("mimeType", row[AgendaItemAttachmentTable.mimeType])
                                put("sizeBytes", row[AgendaItemAttachmentTable.sizeBytes])
                                put("createdAt", row[AgendaItemAttachmentTable.createdAt].toString())
                            },
                        )
                    }
            }
        }

    override fun eraseMember(
        memberId: Uuid,
        mode: ErasureMode,
    ): List<TableErasureOutcome> {
        val uploadedBefore = AgendaItemAttachmentTable.selectAll().where { AgendaItemAttachmentTable.uploaderId eq memberId }.count()
        val keys =
            if (mode == ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED) {
                AgendaItemAttachmentStore.deleteAllUploadedByInTx(memberId)
            } else {
                emptyList()
            }
        if (keys.isNotEmpty()) AgendaItemAttachmentStore.deleteFiles(root = agendaAttachmentStorageRoot, keys = keys)
        return listOf(
            TableErasureOutcome(
                table = "agenda_item_attachment",
                rowsDeleted = keys.size,
                rowsRetained = (uploadedBefore - keys.size).toInt(),
                retentionReason =
                    "Sitzungsunterlage, fuer alle Mitglieder sichtbar wie der Tagesordnungspunkt selbst; nur unter " +
                        "HARD_DELETE_WHERE_UNCONSTRAINED werden die selbst hochgeladenen Dateien samt Zeilen geloescht",
            ),
        )
    }
}
