package network.lapis.cloud.server.governance.session

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.MeetingPreparationNoteTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.db.withSavepoint
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/**
 * V1.9.387 -- the ONLY reader and writer of `meeting_preparation_note` (a tripwire test pins it). Exceptions: the DSGVO contributor, which goes
 * through the functions here, and the generic backup/restore code. Every function must run inside a transaction; the callers have checked the
 * right ([MeetingPreparationNoteAccess]) before they call any of them.
 */
internal object MeetingPreparationNoteStore {
    fun listForMeetingInTx(meetingId: Uuid): List<ResultRow> =
        MeetingPreparationNoteTable
            .selectAll()
            .where { MeetingPreparationNoteTable.meetingId eq meetingId }
            .orderBy(MeetingPreparationNoteTable.createdAt to SortOrder.ASC, MeetingPreparationNoteTable.id to SortOrder.ASC)
            .toList()

    fun rowForItemInTx(itemId: Uuid): ResultRow? =
        MeetingPreparationNoteTable.selectAll().where { MeetingPreparationNoteTable.agendaItemId eq itemId }.singleOrNull()

    /** First insert of a note (version 1). `false` when another transaction was first (unique violation inside a savepoint). */
    fun insertFirstInTx(
        meetingId: Uuid,
        itemId: Uuid,
        body: String,
        authorId: Uuid,
        now: LocalDateTime,
    ): Boolean =
        try {
            withSavepoint(name = "prep_note_insert") {
                MeetingPreparationNoteTable.insert {
                    it[id] = Uuid.random()
                    it[MeetingPreparationNoteTable.meetingId] = meetingId
                    it[agendaItemId] = itemId
                    it[MeetingPreparationNoteTable.body] = body
                    it[version] = 1L
                    it[lastAuthorMemberId] = authorId
                    it[createdAt] = now
                    it[updatedAt] = now
                }
            }
            true
        } catch (e: ExposedSQLException) {
            if (e.isUniqueViolation()) false else throw e
        }

    /** Compare-and-set on [expectedVersion]; returns the number of changed rows (0 = somebody else was first). */
    fun updateInTx(
        id: Uuid,
        expectedVersion: Long,
        body: String,
        authorId: Uuid,
        now: LocalDateTime,
    ): Int =
        MeetingPreparationNoteTable.update({
            (MeetingPreparationNoteTable.id eq id) and (MeetingPreparationNoteTable.version eq expectedVersion)
        }) {
            it[MeetingPreparationNoteTable.body] = body
            it[version] = expectedVersion + 1
            it[lastAuthorMemberId] = authorId
            it[updatedAt] = now
        }

    /** Compare-and-delete on [expectedVersion]; returns the number of deleted rows. */
    fun deleteInTx(
        id: Uuid,
        expectedVersion: Long,
    ): Int =
        MeetingPreparationNoteTable.deleteWhere {
            (MeetingPreparationNoteTable.id eq id) and (MeetingPreparationNoteTable.version eq expectedVersion)
        }

    /** Both places that delete an agenda item call this first (no ON DELETE CASCADE): the note goes silently with the item. */
    fun deleteAllForItemInTx(itemId: Uuid): Int =
        MeetingPreparationNoteTable.deleteWhere {
            MeetingPreparationNoteTable.agendaItemId eq
                itemId
        }

    /** DSGVO erasure: the text stays (working material of the Sitzung), the reference to the person goes. */
    fun anonymizeAuthorInTx(memberId: Uuid): Int =
        MeetingPreparationNoteTable.update({ MeetingPreparationNoteTable.lastAuthorMemberId eq memberId }) {
            it[lastAuthorMemberId] = null
        }

    /** DSGVO export: metadata of the notes the member wrote last (no text). */
    fun metadataForAuthorInTx(memberId: Uuid): List<ResultRow> =
        MeetingPreparationNoteTable
            .selectAll()
            .where { MeetingPreparationNoteTable.lastAuthorMemberId eq memberId }
            .orderBy(MeetingPreparationNoteTable.updatedAt to SortOrder.ASC, MeetingPreparationNoteTable.id to SortOrder.ASC)
            .toList()
}
