package network.lapis.cloud.server.dsgvo

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import network.lapis.cloud.server.db.generated.MeetingPreparationNoteTable
import network.lapis.cloud.server.governance.session.MeetingPreparationNoteStore
import network.lapis.cloud.shared.domain.ErasureMode
import kotlin.uuid.Uuid

/**
 * V1.9.387 -- the private preparation notes of the chair and the minute taker ([MeetingPreparationNoteTable]).
 *
 * **Export (Art. 15): a plain count, NEVER the text and no metadata.** Only the number of notes the member wrote last; no Sitzung, agenda item,
 * time or length. Reason: the export of a member can be requested by an administrator (`requireSelfOrAdmin`), and
 * a note must not be readable by an administrator; the text is working material of the Sitzung, not information ABOUT the person. What is
 * personal is the authorship, and that is exported.
 *
 * **Erasure**: only the reference to the person (`last_author_member_id`) is set to NULL, in every mode: the text stays as working material of
 * the Sitzung (it is not personal data once the author is gone) and the chair of the Sitzung can still read it. All access goes through
 * [MeetingPreparationNoteStore] (a tripwire pins that).
 */
object MeetingPreparationNotePersonalData : MemberPersonalDataContributor {
    override val sectionKey = "meetingPreparationNotes"
    override val displayName = "Vorbereitungsnotizen zu Sitzungen"
    override val coveredTables = setOf(MeetingPreparationNoteTable)

    override fun exportMember(memberId: Uuid) =
        buildJsonObject {
            // Count only: no Sitzung, agenda item, time or length. The export can be requested by an administrator, who must not
            // learn where a note exists, when it changed or how long it is.
            put("meetingPreparationNoteCount", MeetingPreparationNoteStore.metadataForAuthorInTx(memberId).size)
        }

    override fun eraseMember(
        memberId: Uuid,
        mode: ErasureMode,
    ): List<TableErasureOutcome> {
        val anonymized = MeetingPreparationNoteStore.anonymizeAuthorInTx(memberId)
        return listOf(
            TableErasureOutcome(
                table = "meeting_preparation_note",
                rowsAnonymized = anonymized,
                rowsRetained = anonymized,
                retentionReason =
                    "Arbeitsmaterial der Sitzung (Vorsitz und Protokollfuehrung); nur der Personenbezug (letzter Bearbeiter) " +
                        "wird entfernt, " +
                        "der Text bleibt auch unter HARD_DELETE_WHERE_UNCONSTRAINED erhalten",
            ),
        )
    }
}
